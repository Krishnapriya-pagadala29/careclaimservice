package com.careclaim.appeal;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.careclaim.notification.NotificationService;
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
@RequestMapping("/api/appeals")
@PreAuthorize("hasAnyRole('ADMIN','MEMBER','PROVIDER','CLAIMS_ANALYST')")
class AppealController {
    private static final String SELECT = """
        SELECT a.id, a.claim_id, a.filed_by, a.reviewer_id, a.reason, a.status, a.outcome_note,
            a.corrected_claim_id, a.created_at
        FROM appeals a JOIN claims c ON c.id = a.claim_id JOIN members m ON m.id = c.member_id
        """;
    private final JdbcClient db;
    private final NotificationService notifications;

    AppealController(JdbcClient db, NotificationService notifications) { this.db = db; this.notifications = notifications; }

    @GetMapping
    List<Appeal> list(@RequestParam(defaultValue = "0") int offset, @AuthenticationPrincipal Jwt jwt) {
        if (offset < 0) throw bad("Offset must be nonnegative.");
        String scope = scope(jwt);
        var query = db.sql(SELECT + " WHERE (" + scope + ") ORDER BY a.created_at DESC, a.id LIMIT 50 OFFSET :offset")
            .param("offset", offset);
        if (scope.contains(":actor")) query = query.param("actor", actor(jwt));
        return query.query(Appeal.class).list();
    }

    @GetMapping("/{id}")
    Detail detail(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        var appeal = get(id, jwt, false);
        var history = db.sql("""
            SELECT status, note, changed_at FROM appeal_history WHERE appeal_id = :id ORDER BY id
            """).param("id", id).query(Event.class).list();
        return new Detail(appeal, history);
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('MEMBER','PROVIDER')")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Appeal file(@Valid @RequestBody Create input, @AuthenticationPrincipal Jwt jwt) {
        String scope = ownerScope(jwt);
        var original = db.sql("""
            SELECT a.id, a.outcome FROM claims c JOIN members m ON m.id = c.member_id
            JOIN adjudication_results a ON a.claim_id = c.id AND a.final_decision
            WHERE c.id = :id AND (
            """ + scope + ") FOR UPDATE OF c")
            .param("id", input.claimId()).param("actor", actor(jwt)).query(Original.class)
            .optional().orElseThrow(AppealController::missing);
        if (!List.of("DENIED", "PARTIALLY_APPROVED").contains(original.outcome())) {
            throw bad("Only denied or partially approved claims can be appealed.");
        }
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO appeals (id, claim_id, original_decision_id, filed_by, reason, status)
            VALUES (:id, :claim, :decision, :actor, :reason, 'DRAFT')
            """).param("id", id).param("claim", input.claimId()).param("decision", original.id())
            .param("actor", actor(jwt)).param("reason", input.reason()).update();
        event(id, actor(jwt), "DRAFT", null);
        return get(id, jwt, false);
    }

    @PostMapping("/{id}/submit")
    @PreAuthorize("hasAnyRole('MEMBER','PROVIDER')")
    @Transactional
    Appeal submit(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Appeal appeal = get(id, jwt, true);
        if (!appeal.filedBy().equals(actor(jwt))) throw missing();
        if (appeal.status().equals("SUBMITTED")) return appeal;
        require(appeal, "DRAFT");
        update(id, "SUBMITTED", null, null);
        db.sql("UPDATE claims SET status = 'APPEALED', version = version + 1 WHERE id = :id AND status = 'DENIED'")
            .param("id", appeal.claimId()).update();
        db.sql("""
            INSERT INTO claim_status_history (claim_id, actor_id, status, reason_code)
            VALUES (:id, :actor, 'APPEALED', 'APPEAL_SUBMITTED')
            """).param("id", appeal.claimId()).param("actor", actor(jwt)).update();
        event(id, actor(jwt), "SUBMITTED", null);
        return get(id, jwt, false);
    }

    @PostMapping("/{id}/review")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Appeal review(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Appeal appeal = get(id, jwt, true);
        require(appeal, "SUBMITTED");
        var originalAnalyst = db.sql("SELECT analyst_id FROM claims WHERE id = :id").param("id", appeal.claimId())
            .query((rs, row) -> java.util.Optional.ofNullable(rs.getObject(1, UUID.class))).single();
        if (originalAnalyst.filter(actor(jwt)::equals).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An independent analyst must review this appeal.");
        }
        db.sql("UPDATE appeals SET reviewer_id = :actor WHERE id = :id")
            .param("id", id).param("actor", actor(jwt)).update();
        update(id, "UNDER_REVIEW", null, null);
        event(id, actor(jwt), "UNDER_REVIEW", null);
        return get(id, jwt, false);
    }

    @PostMapping("/{id}/decision")
    @PreAuthorize("hasRole('CLAIMS_ANALYST')")
    @Transactional
    Appeal decide(@PathVariable UUID id, @Valid @RequestBody Decision input, @AuthenticationPrincipal Jwt jwt) {
        Appeal appeal = get(id, jwt, true);
        require(appeal, "UNDER_REVIEW");
        if (!actor(jwt).equals(appeal.reviewerId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This appeal is assigned to another reviewer.");
        }
        UUID corrected = null;
        if (input.outcome() == Outcome.APPROVED) {
            String outcome = db.sql("""
                SELECT a.outcome FROM adjudication_results a JOIN appeals x ON x.original_decision_id = a.id
                WHERE x.id = :id
                """).param("id", id).query(String.class).single();
            if (outcome.equals("DENIED")) corrected = createCorrection(appeal.claimId(), actor(jwt));
        }
        update(id, input.outcome().name(), input.note(), corrected);
        event(id, actor(jwt), input.outcome().name(), input.note());
        return get(id, jwt, false);
    }

    private UUID createCorrection(UUID original, UUID actor) {
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO claims (id, member_id, provider_id, claim_type, status, submitted_at)
            SELECT :id, member_id, provider_id, claim_type, 'SUBMITTED', CURRENT_TIMESTAMP FROM claims WHERE id = :original
            """).param("id", id).param("original", original).update();
        db.sql("""
            INSERT INTO claim_service_lines (claim_id, line_number, procedure_code, diagnosis_code, service_date, units, billed, authorization_id)
            SELECT :id, line_number, procedure_code, diagnosis_code, service_date, units, billed, authorization_id
            FROM claim_service_lines WHERE claim_id = :original
            """).param("id", id).param("original", original).update();
        db.sql("""
            INSERT INTO claim_status_history (claim_id, actor_id, status, reason_code)
            VALUES (:id, :actor, 'SUBMITTED', 'APPEAL_READJUDICATION')
            """).param("id", id).param("actor", actor).update();
        return id;
    }

    private void update(UUID id, String status, String note, UUID corrected) {
        db.sql("""
            UPDATE appeals SET status = :status, outcome_note = :note, corrected_claim_id = :corrected WHERE id = :id
            """).param("id", id).param("status", status).param("note", note).param("corrected", corrected).update();
    }

    private void event(UUID id, UUID actor, String status, String note) {
        if (!status.equals("DRAFT")) notifications.appeal(id, status);
        db.sql("INSERT INTO appeal_history (appeal_id, actor_id, status, note) VALUES (:id, :actor, :status, :note)")
            .param("id", id).param("actor", actor).param("status", status).param("note", note).update();
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, :action, 'APPEAL', :id)
            """).param("actor", actor.toString()).param("action", status).param("id", id.toString()).update();
    }

    private Appeal get(UUID id, Jwt jwt, boolean lock) {
        String scope = scope(jwt);
        var query = db.sql(SELECT + " WHERE a.id = :id AND (" + scope + ")" + (lock ? " FOR UPDATE OF a" : "")).param("id", id);
        if (scope.contains(":actor")) query = query.param("actor", actor(jwt));
        return query.query(Appeal.class).optional().orElseThrow(AppealController::missing);
    }

    private static String scope(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        return roles.contains("ADMIN") || roles.contains("CLAIMS_ANALYST") ? "TRUE" : ownerScope(jwt);
    }

    private static String ownerScope(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        String provider = "EXISTS (SELECT 1 FROM provider_users pu WHERE pu.provider_id = c.provider_id AND pu.user_id = :actor)";
        return roles.contains("PROVIDER") ? (roles.contains("MEMBER") ? provider + " OR m.user_id = :actor" : provider) : "m.user_id = :actor";
    }

    private static void require(Appeal appeal, String status) {
        if (!appeal.status().equals(status)) throw new ResponseStatusException(HttpStatus.CONFLICT, "Invalid appeal transition.");
    }

    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
    private static ResponseStatusException missing() { return new ResponseStatusException(HttpStatus.NOT_FOUND, "Appeal or claim not found."); }
    private static ResponseStatusException bad(String reason) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason); }

    enum Outcome { APPROVED, REJECTED }
    record Create(@NotNull UUID claimId, @NotBlank @Size(max=2000) String reason) {}
    record Decision(@NotNull Outcome outcome, @NotBlank @Size(max=2000) String note) {}
    record Original(UUID id, String outcome) {}
    record Appeal(UUID id, UUID claimId, UUID filedBy, UUID reviewerId, String reason, String status,
        String outcomeNote, UUID correctedClaimId, OffsetDateTime createdAt) {}
    record Event(String status, String note, OffsetDateTime changedAt) {}
    record Detail(Appeal appeal, List<Event> history) {}
}
