package com.careclaim.payment;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.careclaim.notification.NotificationService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/payments")
@PreAuthorize("hasAnyRole('ADMIN','PAYMENT_ANALYST','MEMBER','PROVIDER')")
class PaymentController {
    private static final String CLAIM_SCOPE = """
        SELECT c.id, c.status, m.member_number, c.provider_id, a.outcome,
            (a.breakdown->>'insurancePayable')::numeric AS insurance_payable,
            (a.breakdown->>'patientResponsibility')::numeric AS patient_responsibility,
            (a.breakdown->>'allowed')::numeric AS allowed, (a.breakdown->>'billed')::numeric AS billed,
            (a.breakdown->>'denied')::numeric AS denied,
            p.id AS payment_id, p.processed_at
        FROM claims c JOIN members m ON m.id = c.member_id
        JOIN adjudication_results a ON a.claim_id = c.id AND a.final_decision
        LEFT JOIN payments p ON p.claim_id = c.id
        """;
    private final JdbcClient db;
    private final NotificationService notifications;

    PaymentController(JdbcClient db, NotificationService notifications) {
        this.db = db;
        this.notifications = notifications;
    }

    @GetMapping
    List<Explanation> list(@RequestParam(defaultValue = "false") boolean history,
        @RequestParam(defaultValue = "0") int offset, @AuthenticationPrincipal Jwt jwt) {
        if (offset < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Offset must be nonnegative.");
        String scope = scope(jwt);
        String filter = history ? "p.id IS NOT NULL"
            : "p.id IS NULL AND c.status IN ('APPROVED','PARTIALLY_APPROVED','PAYMENT_PENDING')"
                + " AND (a.breakdown->>'insurancePayable')::numeric > 0";
        var query = db.sql(CLAIM_SCOPE + " WHERE (" + scope + ") AND " + filter
            + " ORDER BY COALESCE(p.processed_at, c.created_at) DESC, c.id LIMIT 50 OFFSET :offset").param("offset", offset);
        if (scope.contains(":actor")) query = query.param("actor", actor(jwt));
        return query.query(Explanation.class).list();
    }

    @GetMapping("/{id}/eob")
    Explanation eob(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        return lookup(id, jwt, false);
    }

    @PostMapping("/{id}/process")
    @PreAuthorize("hasRole('PAYMENT_ANALYST')")
    @Transactional
    Explanation process(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        db.sql("SELECT id FROM claims WHERE id = :id FOR UPDATE").param("id", id).query(UUID.class).optional()
            .orElseThrow(PaymentController::missing);
        var claim = lookup(id, jwt, false);
        if (claim.paymentId() != null) return claim;
        if (!List.of("APPROVED", "PARTIALLY_APPROVED", "PAYMENT_PENDING").contains(claim.status())
            || claim.insurancePayable().signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This claim is not eligible for payment.");
        }
        UUID payment = UUID.randomUUID();
        recordStatus(id, actor(jwt), "PAYMENT_PENDING");
        db.sql("""
            INSERT INTO payments (id, claim_id, amount, status, processed_by)
            VALUES (:id, :claim, :amount, 'PROCESSED', :actor)
            """).param("id", payment).param("claim", id).param("amount", claim.insurancePayable())
            .param("actor", actor(jwt)).update();
        db.sql("UPDATE claims SET status = 'PAID', version = version + 1 WHERE id = :id").param("id", id).update();
        recordStatus(id, actor(jwt), "PAID");
        notifications.claim(id, "PAID", "PAYMENT", "PAYMENT:" + payment);
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, 'SIMULATED_PAYMENT_PROCESSED', 'PAYMENT', :id)
            """).param("actor", actor(jwt).toString()).param("id", payment.toString()).update();
        return lookup(id, jwt, false);
    }

    private void recordStatus(UUID id, UUID actor, String status) {
        db.sql("""
            INSERT INTO claim_status_history (claim_id, actor_id, status, reason_code)
            VALUES (:id, :actor, :status, 'SIMULATED_PAYMENT')
            """).param("id", id).param("actor", actor).param("status", status).update();
    }

    private Explanation lookup(UUID id, Jwt jwt, boolean lock) {
        String scope = scope(jwt);
        var query = db.sql(CLAIM_SCOPE + " WHERE c.id = :id AND (" + scope + ")" + (lock ? " FOR UPDATE OF c" : ""))
            .param("id", id);
        if (scope.contains(":actor")) query = query.param("actor", actor(jwt));
        return query.query(Explanation.class).optional().orElseThrow(PaymentController::missing);
    }

    private static String scope(Jwt jwt) {
        var roles = jwt.getClaimAsStringList("roles");
        if (roles.contains("ADMIN") || roles.contains("PAYMENT_ANALYST")) return "TRUE";
        String provider = "EXISTS (SELECT 1 FROM provider_users WHERE provider_id = c.provider_id AND user_id = :actor)";
        if (roles.contains("PROVIDER")) return roles.contains("MEMBER") ? provider + " OR m.user_id = :actor" : provider;
        return "m.user_id = :actor";
    }

    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Explanation of benefits not found.");
    }

    record Explanation(UUID id, String status, String memberNumber, UUID providerId, String outcome,
        BigDecimal insurancePayable, BigDecimal patientResponsibility, BigDecimal allowed, BigDecimal billed,
        BigDecimal denied, UUID paymentId, OffsetDateTime processedAt) {}
}
