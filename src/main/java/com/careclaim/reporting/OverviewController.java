package com.careclaim.reporting;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/overview")
class OverviewController {
    private final JdbcClient db;
    private final ObjectProvider<OverviewCache> caches;

    OverviewController(JdbcClient db, ObjectProvider<OverviewCache> caches) {
        this.db = db;
        this.caches = caches;
    }

    @GetMapping
    Overview overview(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
                      @AuthenticationPrincipal Jwt jwt) {
        LocalDate end = to == null ? LocalDate.now(ZoneOffset.UTC) : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end) || start.plusYears(2).isBefore(end) || end.getYear() > 9999) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose a valid date range of up to two years.");
        }
        var roles = jwt.getClaimAsStringList("roles");
        UUID actor = UUID.fromString(jwt.getSubject());
        String key = "careclaim:overview:v1:" + actor + ":" + start + ":" + end + ":" + String.join(",", roles.stream().sorted().toList());
        OverviewCache cache = caches.getIfAvailable();
        if (cache != null) {
            var cached = cache.read(key);
            if (cached.isPresent()) return cached.get();
        }
        boolean admin = roles.contains("ADMIN");
        boolean reviewer = roles.contains("MEDICAL_REVIEWER");
        boolean analyst = roles.contains("CLAIMS_ANALYST");
        boolean payer = roles.contains("PAYMENT_ANALYST");
        boolean provider = roles.contains("PROVIDER");
        boolean member = roles.contains("MEMBER");
        Map<String, Long> metrics = new LinkedHashMap<>();

        if (admin) {
            metrics.put("Total members", db.sql("SELECT count(*) FROM members").query(Long.class).single());
            metrics.put("Active providers", db.sql("SELECT count(*) FROM providers WHERE active").query(Long.class).single());
            metrics.put("Active policies", db.sql("SELECT count(*) FROM policies WHERE status = 'ACTIVE'").query(Long.class).single());
        }

        String claimScope = admin || payer ? "TRUE" : analyst ? "(c.analyst_id = :actor OR c.status = 'SUBMITTED')"
            : provider ? "EXISTS (SELECT 1 FROM provider_users u WHERE u.user_id = :actor AND u.provider_id = c.provider_id)"
            : member ? "EXISTS (SELECT 1 FROM members m WHERE m.user_id = :actor AND m.id = c.member_id) AND c.status <> 'DRAFT'"
            : "FALSE";
        List<StatusCount> claims = counts("claims", "c", claimScope, start, end, actor);
        if (admin || analyst || payer || provider || member) {
            metrics.put("Claims in period", claims.stream().mapToLong(StatusCount::total).sum());
            metrics.put("Approved claims", claims.stream().filter(row -> List.of("APPROVED", "PARTIALLY_APPROVED", "PAID").contains(row.status()))
                .mapToLong(StatusCount::total).sum());
            metrics.put("Pending claims", claims.stream()
                .filter(row -> List.of("SUBMITTED", "VALIDATED", "UNDER_REVIEW", "PENDING_INFORMATION", "ADJUDICATED").contains(row.status()))
                .mapToLong(StatusCount::total).sum());
            metrics.put("Denied claims", claims.stream().filter(row -> row.status().equals("DENIED")).mapToLong(StatusCount::total).sum());
        }
        String authScope = admin || reviewer ? "TRUE"
            : provider ? "EXISTS (SELECT 1 FROM provider_users u WHERE u.user_id = :actor AND u.provider_id = a.provider_id)"
            : member ? "EXISTS (SELECT 1 FROM members m WHERE m.user_id = :actor AND m.id = a.member_id) AND a.status <> 'DRAFT'"
            : "FALSE";
        List<StatusCount> auth = counts("prior_authorizations", "a", authScope, start, end, actor);
        if (admin || reviewer || provider || member) {
            metrics.put("Pending authorizations", auth.stream()
                .filter(row -> List.of("SUBMITTED", "UNDER_REVIEW", "ADDITIONAL_INFORMATION_REQUIRED").contains(row.status()))
                .mapToLong(StatusCount::total).sum());
        }
        List<Trend> trend = scoped("""
            SELECT date_trunc('week', c.created_at AT TIME ZONE 'UTC')::date AS week,
                count(*) AS submitted, count(*) FILTER (WHERE c.status IN ('APPROVED','PARTIALLY_APPROVED','PAID')) AS approved,
                count(*) FILTER (WHERE c.status = 'DENIED') AS denied
            FROM claims c WHERE c.created_at >= :from AND c.created_at < :to AND (
            """ + claimScope + ") AND c.submitted_at IS NOT NULL GROUP BY week ORDER BY week", claimScope, start, end, actor)
            .query(Trend.class).list();
        BigDecimal payments = scoped("""
            SELECT COALESCE(sum(p.amount), 0) FROM payments p JOIN claims c ON c.id = p.claim_id
            WHERE p.processed_at >= :from AND p.processed_at < :to AND (
            """ + claimScope + ")", claimScope, start, end, actor).query(BigDecimal.class).single();
        var result = new Overview(metrics, claims, auth, trend, payments);
        if (cache != null) cache.write(key, result);
        return result;
    }

    private List<StatusCount> counts(String table, String alias, String scope, LocalDate from, LocalDate to, UUID actor) {
        String sql = "SELECT " + alias + ".status, count(*) AS total FROM " + table + " " + alias
            + " WHERE (" + scope + ") AND " + alias + ".created_at >= :from AND " + alias + ".created_at < :to"
            + " GROUP BY " + alias + ".status ORDER BY " + alias + ".status";
        return scoped(sql, scope, from, to, actor).query(StatusCount.class).list();
    }

    private JdbcClient.StatementSpec scoped(String sql, String scope, LocalDate from, LocalDate to, UUID actor) {
        var query = db.sql(sql).param("from", from.atStartOfDay().atOffset(ZoneOffset.UTC))
            .param("to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        if (scope.contains(":actor")) {
            query = query.param("actor", actor);
        }
        return query;
    }

    record StatusCount(String status, long total) {}
    record Trend(LocalDate week, long submitted, long approved, long denied) {}
    record Overview(Map<String, Long> metrics, List<StatusCount> claims, List<StatusCount> authorizations,
        List<Trend> trend, BigDecimal simulatedPayments) {}
}
