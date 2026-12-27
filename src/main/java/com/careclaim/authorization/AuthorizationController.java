package com.careclaim.authorization;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import com.careclaim.notification.NotificationService;
import com.careclaim.eligibility.EligibilityService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/authorizations")
@PreAuthorize("hasAnyRole('ADMIN', 'PROVIDER', 'MEMBER', 'MEDICAL_REVIEWER')")
class AuthorizationController {
    private static final String FIELDS = """
        SELECT a.id, a.member_id, m.member_number, a.provider_id, a.procedure_code, a.diagnosis_code,
            a.justification, a.starts_on, a.ends_on, a.requested_units, a.approved_units, a.consumed_units,
            a.priority, a.status, a.reviewer_id, a.submitted_at FROM prior_authorizations a
        JOIN members m ON m.id = a.member_id
        """;
    private final JdbcClient db;
    private final EligibilityService eligibility;
    private final NotificationService notifications;

    AuthorizationController(JdbcClient db, EligibilityService eligibility, NotificationService notifications) {
        this.db = db;
        this.eligibility = eligibility;
        this.notifications = notifications;
    }

    @GetMapping
    List<View> list(@RequestParam(required = false) Status status,
        @RequestParam(required = false) String q, @RequestParam(required = false) UUID providerId,
        @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
        @RequestParam(defaultValue = "0") int offset, @AuthenticationPrincipal Jwt jwt) {
        if (offset < 0) throw bad("Offset must be nonnegative.");
        if (from != null && to != null && from.isAfter(to)) throw bad("Invalid date range.");
        String filter = (status == null ? "" : " AND a.status = :status")
            + (q == null ? "" : " AND position(lower(:q) IN lower(a.id::text || ' ' || m.member_number || ' ' || a.procedure_code)) > 0")
            + (providerId == null ? "" : " AND a.provider_id = :provider")
            + (from == null ? "" : " AND a.ends_on >= :from")
            + (to == null ? "" : " AND a.starts_on <= :to");
        var query = db.sql(FIELDS + " WHERE (" + scope(jwt) + ")" + filter
            + " ORDER BY (a.priority = 'URGENT') DESC, a.created_at DESC, a.id LIMIT 50 OFFSET :offset")
            .param("offset", offset);
        if (!staff(jwt)) query = query.param("actor", actor(jwt));
        if (status != null) query = query.param("status", status.name());
        if (q != null) query = query.param("q", q.strip());
        if (providerId != null) query = query.param("provider", providerId);
        if (from != null) query = query.param("from", from);
        if (to != null) query = query.param("to", to);
        return query.query(View.class).list();
    }

          @GetMapping("/{id}")
    Detail detail(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        View view = find(id, jwt, false);
        List<Event> events = db.sql("""
            SELECT status, changed_at, reason_code, note FROM authorization_status_history
            WHERE authorization_id = :id ORDER BY id
            """).param("id", id).query(Event.class).list();
        return new Detail(view, events);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    View create(@Valid @RequestBody Draft input, @AuthenticationPrincipal Jwt jwt) {
        eligibility.requireProviderAccess(actor(jwt), input.providerId());
        if (input.endsOn().isBefore(input.startsOn())) {
            throw bad("Service end date must be on or after the start date.");
        }
        UUID member = db.sql("SELECT id FROM members WHERE member_number = :number")
            .param("number", input.memberNumber()).query(UUID.class).optional()
            .orElseThrow(() -> bad("Unknown member number."));
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO prior_authorizations (id, member_id, provider_id, procedure_code, diagnosis_code,
                justification, starts_on, ends_on, requested_units, priority, status)
            VALUES (:id, :member, :provider, :code, :diagnosis, :justification, :starts, :ends, :units, :priority, 'DRAFT')
            """).param("id", id).param("member", member).param("provider", input.providerId())
            .param("code", input.procedureCode()).param("diagnosis", input.diagnosisCode())
            .param("justification", input.justification()).param("starts", input.startsOn())
            .param("ends", input.endsOn()).param("units", input.requestedUnits())
            .param("priority", input.priority().name()).update();
        event(id, actor(jwt), Status.DRAFT, null, null);
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    View submit(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        View current = own(id, jwt);
        if (current.status().equals(Status.SUBMITTED.name())) return current;
        require(current, Status.DRAFT);
        var start = eligibility.evaluate(current.memberNumber(), current.providerId(), current.startsOn(), current.procedureCode());
        var end = eligibility.evaluate(current.memberNumber(), current.providerId(), current.endsOn(), current.procedureCode());
        if (!start.eligible() || !end.eligible()) {
            throw bad((!start.eligible() ? start.reason() : end.reason()).name());
        }
        if (!start.terms().enrollmentId().equals(end.terms().enrollmentId())) {
            throw bad("Requested dates must fall within one coverage period.");
        }
        db.sql("UPDATE prior_authorizations SET status = 'SUBMITTED', submitted_at = CURRENT_TIMESTAMP WHERE id = :id")
            .param("id", id).update();
        event(id, actor(jwt), Status.SUBMITTED, null, null);
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/review")
    @PreAuthorize("hasRole('MEDICAL_REVIEWER')")
    @Transactional
    View review(@PathVariable UUID id, @Valid @RequestBody Review input, @AuthenticationPrincipal Jwt jwt) {
        View current = find(id, jwt, true);
        UUID actor = actor(jwt);
        if (current.reviewerId() != null && !current.reviewerId().equals(actor)) {
            throw conflict("Another reviewer is assigned to this request.");
        }
        if (input.status() == Status.UNDER_REVIEW) {
            require(current, Status.SUBMITTED);
        } else {
            require(current, Status.UNDER_REVIEW);
            if (!Set.of(Status.APPROVED, Status.PARTIALLY_APPROVED, Status.DENIED,
                    Status.ADDITIONAL_INFORMATION_REQUIRED).contains(input.status())) {
                throw bad("Unsupported review status.");
            }
        }
        int units = input.approvedUnits() == null ? 0 : input.approvedUnits();
        boolean validUnits = switch (input.status()) {
            case APPROVED -> units == current.requestedUnits();
            case PARTIALLY_APPROVED -> units > 0 && units < current.requestedUnits();
            default -> units == 0;
        };
        if (!validUnits) throw bad("Approved units are inconsistent with this decision.");
        if (Set.of(Status.DENIED, Status.PARTIALLY_APPROVED, Status.ADDITIONAL_INFORMATION_REQUIRED).contains(input.status())
            && (input.reasonCode() == null || input.reasonCode().isBlank() || input.note() == null || input.note().isBlank())) {
            throw bad("A reason code and note are required for this decision.");
        }
        db.sql("""
            UPDATE prior_authorizations SET status = :status, approved_units = :units, reviewer_id = :actor
            WHERE id = :id
            """).param("id", id).param("status", input.status().name())
            .param("units", units).param("actor", actor).update();
        event(id, actor, input.status(), input.reasonCode(), input.note());
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/respond")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    View respond(@PathVariable UUID id, @Valid @RequestBody Response input, @AuthenticationPrincipal Jwt jwt) {
        require(own(id, jwt), Status.ADDITIONAL_INFORMATION_REQUIRED);
        db.sql("UPDATE prior_authorizations SET status = 'UNDER_REVIEW' WHERE id = :id").param("id", id).update();
        event(id, actor(jwt), Status.UNDER_REVIEW, "INFORMATION_SUPPLIED", input.note());
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    View cancel(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        View current = own(id, jwt);
        require(current, Status.DRAFT, Status.SUBMITTED, Status.ADDITIONAL_INFORMATION_REQUIRED);
        db.sql("UPDATE prior_authorizations SET status = 'CANCELLED' WHERE id = :id").param("id", id).update();
        event(id, actor(jwt), Status.CANCELLED, null, null);
        return find(id, jwt, false);
    }

    private void event(UUID id, UUID actor, Status status, String reason, String note) {
        if (status != Status.DRAFT) notifications.authorization(id, status.name());
        db.sql("""
            INSERT INTO authorization_status_history (authorization_id, actor_id, status, reason_code, note)
            VALUES (:id, :actor, :status, :reason, :note)
            """).param("id", id).param("actor", actor).param("status", status.name())
            .param("reason", reason).param("note", note).update();
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, :status, 'AUTHORIZATION', :id)
            """).param("actor", actor.toString()).param("status", status.name()).param("id", id.toString()).update();
    }

    private View find(UUID id, Jwt jwt, boolean lock) {
        var query = db.sql(FIELDS + " WHERE a.id = :id AND (" + scope(jwt) + ")" + (lock ? " FOR UPDATE OF a" : ""))
            .param("id", id);
        if (!staff(jwt)) query = query.param("actor", actor(jwt));
        return query.query(View.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Authorization not found."));
    }

    private View own(UUID id, Jwt jwt) {
        View current = find(id, jwt, true);
        eligibility.requireProviderAccess(actor(jwt), current.providerId());
        return current;
    }

    private static String scope(Jwt jwt) {
        if (staff(jwt)) return "TRUE";
        var roles = jwt.getClaimAsStringList("roles");
        if (roles.contains("PROVIDER") && roles.contains("MEMBER")) {
            return "m.user_id = :actor OR EXISTS (SELECT 1 FROM provider_users pu WHERE pu.user_id = :actor AND pu.provider_id = a.provider_id)";
        }
        if (roles.contains("PROVIDER")) {
            return "EXISTS (SELECT 1 FROM provider_users pu WHERE pu.user_id = :actor AND pu.provider_id = a.provider_id)";
        }
        return "m.user_id = :actor AND a.status <> 'DRAFT'";
    }

    private static boolean staff(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        return roles.contains("ADMIN") || roles.contains("MEDICAL_REVIEWER");
    }

    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }

    private static void require(View current, Status... statuses) {
        if (!Set.of(statuses).contains(Status.valueOf(current.status()))) {
            throw conflict("Action is unavailable from " + current.status() + ".");
        }
    }

    private static ResponseStatusException bad(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    enum Status { DRAFT, SUBMITTED, UNDER_REVIEW, APPROVED, PARTIALLY_APPROVED, DENIED,
        ADDITIONAL_INFORMATION_REQUIRED, CANCELLED, EXPIRED }
    enum Priority { ROUTINE, URGENT }
    record Draft(@NotBlank @Size(max=30) String memberNumber, @NotNull UUID providerId,
        @NotBlank @Size(max=16) String procedureCode, @NotBlank @Size(max=16) String diagnosisCode,
        @NotBlank @Size(max=4000) String justification, @NotNull LocalDate startsOn, @NotNull LocalDate endsOn,
        @Min(1) @Max(10000) int requestedUnits, @NotNull Priority priority) {}
    record Review(@NotNull Status status, @PositiveOrZero Integer approvedUnits,
        @Size(max=40) String reasonCode, @Size(max=2000) String note) {}
    record Response(@NotBlank @Size(max=2000) String note) {}
    record View(UUID id, UUID memberId, String memberNumber, UUID providerId, String procedureCode,
        String diagnosisCode, String justification, LocalDate startsOn, LocalDate endsOn, int requestedUnits,
        int approvedUnits, int consumedUnits, String priority, String status, UUID reviewerId, OffsetDateTime submittedAt) {}
    record Event(String status, OffsetDateTime changedAt, String reasonCode, String note) {}
    record Detail(View authorization, List<Event> history) {}
}
