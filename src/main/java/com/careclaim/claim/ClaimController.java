package com.careclaim.claim;

import static com.careclaim.claim.ClaimModels.*;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import com.careclaim.notification.NotificationService;
import java.util.stream.Collectors;
import com.careclaim.eligibility.EligibilityService;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/claims")
@PreAuthorize("hasAnyRole('ADMIN','PROVIDER','MEMBER','CLAIMS_ANALYST','PAYMENT_ANALYST')")
class ClaimController {
    private static final String SELECT = """
        SELECT c.id, c.member_id, m.member_number, c.provider_id, c.claim_type, c.status, c.analyst_id,
            c.submitted_at, c.created_at, c.version,
            COALESCE((SELECT sum(l.billed) FROM claim_service_lines l WHERE l.claim_id = c.id), 0) AS billed
        FROM claims c JOIN members m ON m.id = c.member_id
        """;
    private static final Set<String> FINALIZED = Set.of("APPROVED", "PARTIALLY_APPROVED", "DENIED", "PAID", "PAYMENT_PENDING", "APPEALED");
    private final JdbcClient db;
    private final EligibilityService eligibility;
    private final ClaimAdjudication adjudication;
    private final NotificationService notifications;

    ClaimController(JdbcClient db, EligibilityService eligibility, ClaimAdjudication adjudication, NotificationService notifications) {
        this.db = db;
        this.eligibility = eligibility;
        this.adjudication = adjudication;
        this.notifications = notifications;
    }

    @GetMapping
    List<Header> list(@RequestParam(required = false) Status status, @RequestParam(required = false) String memberNumber,
        @RequestParam(required = false) UUID providerId, @RequestParam(required = false) String q,
        @RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
        @RequestParam(defaultValue = "NEWEST") SortOrder sort, @RequestParam(defaultValue = "0") int offset,
        @AuthenticationPrincipal Jwt jwt) {
        if (offset < 0) throw bad("Offset must be nonnegative.");
        return search(new Search(status, memberNumber, providerId, q, from, to, sort), 50, offset, jwt);
    }

    @GetMapping("/export")
    ResponseEntity<String> export(@RequestParam(required = false) Status status,
        @RequestParam(required = false) String memberNumber, @RequestParam(required = false) UUID providerId,
        @RequestParam(required = false) String q, @RequestParam(required = false) LocalDate from,
        @RequestParam(required = false) LocalDate to, @RequestParam(defaultValue = "NEWEST") SortOrder sort,
        @AuthenticationPrincipal Jwt jwt) {
              String csv = search(new Search(status, memberNumber, providerId, q, from, to, sort), 1000, 0, jwt).stream()
            .map(row -> row.id() + "," + row.claimType() + "," + row.status() + "," + row.billed()
                + "," + (row.submittedAt() == null ? "" : row.submittedAt()))
            .collect(Collectors.joining("\r\n", "Claim ID,Type,Status,Billed,Submitted\r\n", "\r\n"));
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=claims.csv")
            .header(HttpHeaders.CONTENT_TYPE, "text/csv; charset=utf-8").body(csv);
    }

    @GetMapping("/{id}")
    Detail get(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        var header = find(id, jwt, false);
        Breakdown result = header.status().equals("ADJUDICATED") || FINALIZED.contains(header.status())
            ? adjudication.latest(id) : null;
        var history = db.sql("""
            SELECT status, reason_code, note, changed_at FROM claim_status_history WHERE claim_id = :id ORDER BY id
            """).param("id", id).query(Event.class).list();
        return new Detail(header, lines(id), history, result);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    Header create(@Valid @RequestBody Draft input, @AuthenticationPrincipal Jwt jwt) {
        eligibility.requireProviderAccess(actor(jwt), input.providerId());
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO claims (id, member_id, provider_id, claim_type, status)
            VALUES (:id, :member, :provider, :type, 'DRAFT')
            """).param("id", id).param("member", member(input.memberNumber()))
            .param("provider", input.providerId()).param("type", input.claimType().name()).update();
        replaceLines(id, input.lines());
        event(id, actor(jwt), Status.DRAFT, null, null);
        return find(id, jwt, false);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    Header update(@PathVariable UUID id, @RequestParam long version, @Valid @RequestBody Draft input,
                  @AuthenticationPrincipal Jwt jwt) {
        Header current = own(id, jwt);
        allow(current, Status.DRAFT, Status.VALIDATION_FAILED);
        if (version != current.version()) throw conflict("The draft changed. Reload it before saving.");
        if (!current.providerId().equals(input.providerId())) throw bad("A draft cannot change provider.");
        db.sql("""
            UPDATE claims SET member_id = :member, claim_type = :type, status = 'DRAFT',
                fingerprint = NULL, version = version + 1 WHERE id = :id
            """).param("member", member(input.memberNumber())).param("type", input.claimType().name()).param("id", id).update();
        replaceLines(id, input.lines());
        event(id, actor(jwt), Status.DRAFT, "DRAFT_UPDATED", null);
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    Header submit(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Header current = own(id, jwt);
        if (current.submittedAt() != null && !current.status().equals("DRAFT")) return current;
        allow(current, Status.DRAFT);
        db.sql("SELECT id FROM members WHERE id = :member FOR UPDATE").param("member", current.memberId()).query(UUID.class).single();
        String fingerprint = fingerprint(current, lines(id));
        boolean duplicate = db.sql("""
            SELECT EXISTS (SELECT 1 FROM claims WHERE fingerprint = :hash AND id <> :id
                AND status NOT IN ('DRAFT','VALIDATION_FAILED','CANCELLED'))
            """).param("hash", fingerprint).param("id", id).query(Boolean.class).single();
        if (duplicate) {
            change(id, actor(jwt), Status.VALIDATION_FAILED, "DUPLICATE_CLAIM", null);
        } else {
            db.sql("UPDATE claims SET fingerprint = :hash, submitted_at = CURRENT_TIMESTAMP WHERE id = :id")
                .param("hash", fingerprint).param("id", id).update();
            change(id, actor(jwt), Status.SUBMITTED, null, null);
        }
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/review")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Header beginReview(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Header current = find(id, jwt, true);
        allow(current, Status.SUBMITTED);
        var lines = lines(id);
        if (lines.isEmpty()) {
            change(id, actor(jwt), Status.VALIDATION_FAILED, "MISSING_SERVICE_LINES", null);
            return find(id, jwt, false);
        }
        change(id, actor(jwt), Status.VALIDATED, null, null);
        db.sql("UPDATE claims SET analyst_id = :analyst WHERE id = :id")
            .param("analyst", actor(jwt)).param("id", id).update();
        change(id, actor(jwt), Status.UNDER_REVIEW, null, null);
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/adjudicate")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Detail preview(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Header current = assigned(id, jwt);
        allow(current, Status.UNDER_REVIEW, Status.ADJUDICATED);
        adjudication.save(id, adjudication.calculate(current, lines(id), false), false);
        change(id, actor(jwt), Status.ADJUDICATED, null, null);
        return get(id, jwt);
    }

    @PostMapping("/{id}/finalize")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Detail finalizeDecision(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Header current = assigned(id, jwt);
        if (FINALIZED.contains(current.status())) return get(id, jwt);
        allow(current, Status.ADJUDICATED);
        var lines = lines(id);
        var previous = adjudication.latest(id);
        var finalResult = adjudication.calculate(current, lines, true);
        if (!adjudication.equivalent(previous, finalResult)) {
            boolean authConflict = finalResult.lines().stream()
                .anyMatch(line -> line.amounts().reason().equals("AUTHORIZATION_UNAVAILABLE"));
            change(id, actor(jwt), Status.UNDER_REVIEW,
                authConflict ? "AUTHORIZATION_BALANCE_CHANGED" : "ADJUDICATION_INPUTS_CHANGED", null);
        } else {
            adjudication.commit(current, lines, finalResult);
            change(id, actor(jwt), finalResult.outcome(), null, null);
        }
        return get(id, jwt);
    }

    @PostMapping("/{id}/override-denial")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Detail denyWithOverride(@PathVariable UUID id, @Valid @RequestBody Note input, @AuthenticationPrincipal Jwt jwt) {
        Header current = assigned(id, jwt);
        if (current.status().equals("DENIED")) return get(id, jwt);
        allow(current, Status.ADJUDICATED);
        adjudication.overrideWithDenial(id, adjudication.latest(id));
        change(id, actor(jwt), Status.DENIED, "ANALYST_OVERRIDE_DENIAL", input.note());
        return get(id, jwt);
    }

    @PostMapping("/{id}/request-information")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Header requestInformation(@PathVariable UUID id, @Valid @RequestBody Note input, @AuthenticationPrincipal Jwt jwt) {
        allow(assigned(id, jwt), Status.UNDER_REVIEW, Status.ADJUDICATED);
        change(id, actor(jwt), Status.PENDING_INFORMATION, "INFORMATION_REQUIRED", input.note());
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/respond")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    Header respond(@PathVariable UUID id, @Valid @RequestBody Note input, @AuthenticationPrincipal Jwt jwt) {
        allow(own(id, jwt), Status.PENDING_INFORMATION);
        change(id, actor(jwt), Status.UNDER_REVIEW, "INFORMATION_SUPPLIED", input.note());
        return find(id, jwt, false);
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasRole('PROVIDER')")
    @Transactional
    Header cancel(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        allow(own(id, jwt), Status.DRAFT, Status.SUBMITTED, Status.VALIDATION_FAILED);
        change(id, actor(jwt), Status.CANCELLED, null, null);
        return find(id, jwt, false);
    }

    private List<Header> search(Search input, int limit, int offset, Jwt jwt) {
        if (input.from() != null && input.to() != null && input.from().isAfter(input.to())) {
            throw bad("The start date must be on or before the end date.");
        }
        String filter = (input.status() == null ? "" : " AND c.status = :status")
            + (input.memberNumber() == null ? "" : " AND m.member_number = :member")
            + (input.providerId() == null ? "" : " AND c.provider_id = :provider")
            + (input.q() == null ? "" : " AND position(lower(:q) IN lower(c.id::text || ' ' || m.member_number)) > 0")
            + (input.from() == null ? "" : " AND c.created_at >= :from")
            + (input.to() == null ? "" : " AND c.created_at < :to");
        var query = db.sql(SELECT + " WHERE (" + scope(jwt) + ")" + filter
            + " ORDER BY " + input.sort().sql + ", c.id LIMIT :limit OFFSET :offset")
            .param("limit", limit).param("offset", offset);
        if (!staff(jwt)) query = query.param("actor", actor(jwt));
        if (input.status() != null) query = query.param("status", input.status().name());
        if (input.memberNumber() != null) query = query.param("member", input.memberNumber());
        if (input.providerId() != null) query = query.param("provider", input.providerId());
        if (input.q() != null) query = query.param("q", input.q().strip());
        if (input.from() != null) query = query.param("from", input.from().atStartOfDay().atOffset(ZoneOffset.UTC));
        if (input.to() != null) query = query.param("to", input.to().plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        return query.query(Header.class).list();
    }

    enum SortOrder {
        NEWEST("c.created_at DESC"), OLDEST("c.created_at ASC"), HIGHEST_BILLED("billed DESC");
        final String sql;
        SortOrder(String sql) { this.sql = sql; }
    }

    record Search(Status status, String memberNumber, UUID providerId, String q, LocalDate from, LocalDate to, SortOrder sort) {}

          private Header find(UUID id, Jwt jwt, boolean lock) {
        var query = db.sql(SELECT + " WHERE c.id = :id AND (" + scope(jwt) + ")" + (lock ? " FOR UPDATE OF c" : ""))
            .param("id", id);
        if (!staff(jwt)) query = query.param("actor", actor(jwt));
        return query.query(Header.class).optional()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Claim not found."));
    }

    private Header assigned(UUID claim, Jwt jwt) {
        Header result = find(claim, jwt, true);
        if (!actor(jwt).equals(result.analystId())) throw conflict("This claim is assigned to another analyst.");
        return result;
    }

    private Header own(UUID claim, Jwt jwt) {
        Header result = find(claim, jwt, true);
        eligibility.requireProviderAccess(actor(jwt), result.providerId());
        return result;
    }

    private List<Line> lines(UUID id) {
        return db.sql("""
            SELECT line_number, procedure_code, diagnosis_code, service_date, units, billed, authorization_id
            FROM claim_service_lines WHERE claim_id = :id ORDER BY line_number
            """).param("id", id).query(Line.class).list();
    }

    private void replaceLines(UUID id, List<LineInput> inputs) {
        db.sql("DELETE FROM claim_service_lines WHERE claim_id = :id").param("id", id).update();
        for (int index = 0; index < inputs.size(); index++) {
            var line = inputs.get(index);
            db.sql("""
                INSERT INTO claim_service_lines (claim_id, line_number, procedure_code, diagnosis_code, service_date,
                    units, billed, authorization_id) VALUES (:id, :number, :code, :diagnosis, :date, :units, :billed, :authorization)
                """).param("id", id).param("number", index + 1).param("code", line.procedureCode())
                .param("diagnosis", line.diagnosisCode()).param("date", line.serviceDate()).param("units", line.units())
                .param("billed", line.billed()).param("authorization", line.authorizationId()).update();
        }
    }

    private UUID member(String number) {
        return db.sql("SELECT id FROM members WHERE member_number = :number").param("number", number)
            .query(UUID.class).optional().orElseThrow(() -> bad("Unknown member number."));
    }

    private void change(UUID id, UUID actor, Status status, String reason, String note) {
        db.sql("UPDATE claims SET status = :status, version = version + 1 WHERE id = :id")
            .param("id", id).param("status", status.name()).update();
        event(id, actor, status, reason, note);
    }

    private void event(UUID id, UUID actor, Status status, String reason, String note) {
        if (status != Status.DRAFT) notifications.claim(id, status.name(), "CLAIM", UUID.randomUUID().toString());
        db.sql("""
            INSERT INTO claim_status_history (claim_id, actor_id, status, reason_code, note)
            VALUES (:id, :actor, :status, :reason, :note)
            """).param("id", id).param("actor", actor).param("status", status.name())
            .param("reason", reason).param("note", note).update();
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, :action, 'CLAIM', :id)
            """).param("actor", actor.toString()).param("action", status.name()).param("id", id.toString()).update();
    }

    private static String fingerprint(Header header, List<Line> lines) {
        String data = header.memberId() + ":" + header.providerId() + ":" + header.claimType() + ":" + lines.stream()
            .map(line -> line.procedureCode() + ":" + line.diagnosisCode() + ":" + line.serviceDate()
                + ":" + line.units() + ":" + line.billed().stripTrailingZeros().toPlainString())
            .sorted().collect(Collectors.joining("|"));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private static String scope(Jwt jwt) {
        if (staff(jwt)) return "TRUE";
        var roles = jwt.getClaimAsStringList("roles");
        String provider = "EXISTS (SELECT 1 FROM provider_users pu WHERE pu.user_id = :actor AND pu.provider_id = c.provider_id)";
        String member = "(m.user_id = :actor AND c.status <> 'DRAFT')";
        if (roles.contains("PROVIDER")) return roles.contains("MEMBER") ? provider + " OR " + member : provider;
        return member;
    }

    private static boolean staff(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        return roles.contains("ADMIN") || roles.contains("CLAIMS_ANALYST") || roles.contains("PAYMENT_ANALYST");
    }

    private static void allow(Header header, Status... statuses) {
        if (!Set.of(statuses).contains(Status.valueOf(header.status()))) {
            throw conflict("Action is unavailable from " + header.status() + ".");
        }
    }

    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }
    private static ResponseStatusException conflict(String reason) { return new ResponseStatusException(HttpStatus.CONFLICT, reason); }
    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
}
