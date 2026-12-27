package com.careclaim.eligibility;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class EligibilityService {
    private final JdbcClient db;

    public EligibilityService(JdbcClient db) {
        this.db = db;
    }

    public void requireProviderAccess(UUID actor, UUID provider) {
        boolean allowed = db.sql("""
            SELECT EXISTS (SELECT 1 FROM provider_users WHERE provider_id = :provider AND user_id = :actor)
            """).param("provider", provider).param("actor", actor).query(Boolean.class).single();
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider not found.");
        }
    }

    public Result evaluate(String memberNumber, UUID providerId, LocalDate serviceDate, String procedureCode) {
        var provider = db.sql("SELECT active, in_network FROM providers WHERE id = :id")
            .param("id", providerId).query(Provider.class).optional();
        if (provider.isEmpty() || !provider.get().active()) {
            return new Result(Reason.PROVIDER_NOT_ACTIVE, null, null);
        }
        var member = db.sql("SELECT id, status, birth_date FROM members WHERE member_number = :number")
            .param("number", memberNumber).query(Member.class).optional();
        if (member.isEmpty()) {
            return new Result(Reason.MEMBER_NOT_FOUND, null, null);
        }
        if (!member.get().status().equals("ACTIVE")) {
            return new Result(Reason.MEMBER_NOT_ACTIVE, member.get().id(), null);
        }
        if (serviceDate.isBefore(member.get().birthDate())) {
            return new Result(Reason.INVALID_SERVICE_DATE, member.get().id(), null);
        }
        Optional<Terms> terms = db.sql("""
            SELECT e.id AS enrollment_id, p.id AS policy_id, p.revision, p.name AS plan_name, p.cost_share_order, e.starts_on, e.ends_on,
                b.covered, b.in_network_only, b.authorization_required, b.allowed_per_unit, b.copayment,
                b.coinsurance, b.annual_payable_limit,
                GREATEST(p.annual_deductible - COALESCE(a.deductible_used, 0), 0) AS deductible_remaining,
                GREATEST(p.out_of_pocket_max - COALESCE(a.out_of_pocket_used, 0), 0) AS out_of_pocket_remaining,
                CASE WHEN b.annual_payable_limit IS NULL THEN NULL
                    ELSE GREATEST(b.annual_payable_limit - COALESCE(pa.payable_used, 0), 0)
                END AS benefit_remaining
            FROM member_policies e JOIN policies p ON p.id = e.policy_id
            LEFT JOIN policy_benefits b ON b.policy_id = p.id AND b.procedure_code = :code
            LEFT JOIN benefit_accumulators a ON a.enrollment_id = e.id AND a.benefit_year = :year
            LEFT JOIN benefit_payable_accumulators pa ON pa.enrollment_id = e.id
                AND pa.benefit_year = :year AND pa.procedure_code = :code
            WHERE e.member_id = :member AND :date BETWEEN e.starts_on AND e.ends_on
                AND :date BETWEEN p.starts_on AND p.ends_on
                AND p.status IN ('ACTIVE', 'EXPIRED')
            ORDER BY e.starts_on DESC, p.revision DESC, e.id LIMIT 1
            """).param("code", procedureCode).param("year", serviceDate.getYear())
            .param("member", member.get().id()).param("date", serviceDate).query(Terms.class).optional();
        if (terms.isEmpty()) {
            return new Result(Reason.NO_ACTIVE_COVERAGE, member.get().id(), null);
        }
        Terms policy = terms.get();
        Reason reason = Reason.ELIGIBLE;
        if (!Boolean.TRUE.equals(policy.covered())) {
            reason = Reason.PROCEDURE_NOT_COVERED;
        } else if (Boolean.TRUE.equals(policy.inNetworkOnly()) && !provider.get().inNetwork()) {
            reason = Reason.OUT_OF_NETWORK;
        } else if (policy.benefitRemaining() != null && policy.benefitRemaining().signum() == 0) {
            reason = Reason.BENEFIT_LIMIT_EXHAUSTED;
        }
        return new Result(reason, member.get().id(), policy);
    }

    private record Provider(boolean active, boolean inNetwork) {}
    private record Member(UUID id, String status, LocalDate birthDate) {}

    public enum Reason {
        ELIGIBLE, MEMBER_NOT_FOUND, MEMBER_NOT_ACTIVE, PROVIDER_NOT_ACTIVE, INVALID_SERVICE_DATE,
        NO_ACTIVE_COVERAGE, PROCEDURE_NOT_COVERED, OUT_OF_NETWORK, BENEFIT_LIMIT_EXHAUSTED
    }

    public record Terms(UUID enrollmentId, UUID policyId, int revision, String planName, String costShareOrder,
        LocalDate startsOn, LocalDate endsOn, Boolean covered, Boolean inNetworkOnly,
        Boolean authorizationRequired, BigDecimal allowedPerUnit, BigDecimal copayment,
        BigDecimal coinsurance, BigDecimal annualPayableLimit, BigDecimal deductibleRemaining,
        BigDecimal outOfPocketRemaining, BigDecimal benefitRemaining) {}

    public record Result(Reason reason, UUID memberId, Terms terms) {
        public boolean eligible() { return reason == Reason.ELIGIBLE; }
    }
}
