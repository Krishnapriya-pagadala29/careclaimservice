package com.careclaim.claim;

import static com.careclaim.claim.ClaimModels.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.careclaim.adjudication.AdjudicationEngine;
import com.careclaim.authorization.AuthorizationService;
import com.careclaim.eligibility.EligibilityService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
class ClaimAdjudication {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private final JdbcClient db;
    private final ObjectMapper json;
    private final EligibilityService eligibility;
    private final AuthorizationService authorizations;

    ClaimAdjudication(JdbcClient db, ObjectMapper json, EligibilityService eligibility,
                      AuthorizationService authorizations) {
        this.db = db;
        this.json = json;
        this.eligibility = eligibility;
        this.authorizations = authorizations;
    }

    Breakdown calculate(Header claim, List<Line> lines, boolean lock) {
        if (lock) {
            db.sql("SELECT id FROM members WHERE id = :id FOR UPDATE").param("id", claim.memberId()).query(UUID.class).single();
            authorizations.lock(lines.stream().map(Line::authorizationId).filter(java.util.Objects::nonNull)
                .distinct().sorted().toList());
        }
        Map<BenefitYear, Used> balances = new HashMap<>();
        Map<Benefit, BigDecimal> payable = new HashMap<>();
        Map<UUID, Integer> units = new HashMap<>();
        List<LineDecision> decisions = new ArrayList<>(lines.size());

        for (Line line : lines) {
            var result = eligibility.evaluate(claim.memberNumber(), claim.providerId(), line.serviceDate(), line.procedureCode());
            var terms = result.terms();
            if (!result.eligible()) {
                decisions.add(decision(line, terms, AdjudicationEngine.deny(line.billed(), result.reason().name())));
                continue;
            }
            UUID authId = line.authorizationId();
            boolean required = Boolean.TRUE.equals(terms.authorizationRequired());
            if (required && (authId == null || authorizations.available(authId, claim.memberId(), claim.providerId(),
                    line.procedureCode(), line.serviceDate()) - units.getOrDefault(authId, 0) < line.units())) {
                decisions.add(decision(line, terms, AdjudicationEngine.deny(line.billed(),
                    authId == null ? "AUTHORIZATION_REQUIRED" : "AUTHORIZATION_UNAVAILABLE")));
                continue;
            }

            var balance = new BenefitYear(terms.enrollmentId(), line.serviceDate().getYear());
            var benefit = new Benefit(balance, line.procedureCode());
            Used previous = balances.getOrDefault(balance, new Used(ZERO, ZERO));
            var financialTerms = new AdjudicationEngine.Terms(terms.allowedPerUnit(),
                terms.deductibleRemaining().subtract(previous.deductible()).max(ZERO), terms.copayment(),
                terms.coinsurance(), terms.outOfPocketRemaining().subtract(previous.patient()).max(ZERO),
                terms.benefitRemaining() == null ? null
                    : terms.benefitRemaining().subtract(payable.getOrDefault(benefit, ZERO)).max(ZERO),
                AdjudicationEngine.Order.valueOf(terms.costShareOrder()));
            var amounts = AdjudicationEngine.calculate(new AdjudicationEngine.Line(line.units(), line.billed()), financialTerms);
            if (amounts.allowed().signum() > 0 && amounts.denied().compareTo(amounts.allowed()) < 0) {
                if (required) units.merge(authId, line.units(), Integer::sum);
                balances.put(balance, new Used(previous.deductible().add(amounts.deductible()),
                    previous.patient().add(amounts.patientResponsibility())));
                payable.merge(benefit, amounts.insurancePayable(), BigDecimal::add);
            }
            decisions.add(decision(line, terms, amounts));
        }

        BigDecimal billed = sum(decisions, AdjudicationEngine.Decision::billed);
        BigDecimal denied = sum(decisions, AdjudicationEngine.Decision::denied);
        BigDecimal approved = sum(decisions, line -> line.allowed().subtract(line.denied()).max(ZERO));
        Status outcome = approved.signum() == 0 ? Status.DENIED
            : denied.signum() == 0 ? Status.APPROVED : Status.PARTIALLY_APPROVED;
        return new Breakdown(outcome, List.copyOf(decisions), billed, sum(decisions, AdjudicationEngine.Decision::allowed),
            sum(decisions, AdjudicationEngine.Decision::patientResponsibility),
            sum(decisions, AdjudicationEngine.Decision::insurancePayable), denied);
    }

    void commit(Header claim, List<Line> lines, Breakdown result) {
        for (int index = 0; index < lines.size(); index++) {
            Line line = lines.get(index);
            LineDecision decision = result.lines().get(index);
            var amounts = decision.amounts();
            if (decision.enrollmentId() == null || amounts.allowed().compareTo(amounts.denied()) <= 0) continue;
            if (decision.authorizationRequired() && !authorizations.consume(line.authorizationId(),
                    claim.memberId(), claim.providerId(), line.procedureCode(), line.serviceDate(), line.units())) {
                throw new IllegalStateException("Authorization consumption failed after revalidation.");
            }
            UUID enrollment = decision.enrollmentId();
            int year = line.serviceDate().getYear();
            db.sql("""
                INSERT INTO benefit_accumulators (enrollment_id, benefit_year, deductible_used, out_of_pocket_used)
                VALUES (:id, :year, :deductible, :patient) ON CONFLICT (enrollment_id, benefit_year) DO UPDATE SET
                    deductible_used = benefit_accumulators.deductible_used + EXCLUDED.deductible_used,
                    out_of_pocket_used = benefit_accumulators.out_of_pocket_used + EXCLUDED.out_of_pocket_used
                """).param("id", enrollment).param("year", year).param("deductible", amounts.deductible())
                .param("patient", amounts.patientResponsibility()).update();
            db.sql("""
                INSERT INTO benefit_payable_accumulators (enrollment_id, benefit_year, procedure_code, payable_used)
                VALUES (:id, :year, :code, :payable) ON CONFLICT (enrollment_id, benefit_year, procedure_code) DO UPDATE SET
                    payable_used = benefit_payable_accumulators.payable_used + EXCLUDED.payable_used
                """).param("id", enrollment).param("year", year).param("code", line.procedureCode())
                .param("payable", amounts.insurancePayable()).update();
        }
        save(claim.id(), result, true);
    }

    void save(UUID claim, Breakdown result, boolean finalized) {
        UUID id = UUID.randomUUID();
        db.sql("""
            INSERT INTO adjudication_results (id, claim_id, final_decision, outcome, breakdown)
            VALUES (:id, :claim, :finalized, :outcome, CAST(:breakdown AS jsonb))
            """).param("id", id).param("claim", claim).param("finalized", finalized)
            .param("outcome", result.outcome().name()).param("breakdown", encode(result)).update();

        for (LineDecision line : result.lines()) {
            db.sql("""
                INSERT INTO adjudication_rule_results (adjudication_id, line_number, policy_id, policy_revision,
                    reason_code, rule_version) VALUES (:id, :line, :policy, :revision, :reason, :version)
                """).param("id", id).param("line", line.lineNumber()).param("policy", line.policyId())
                .param("revision", line.policyRevision()).param("reason", line.amounts().reason())
                .param("version", line.amounts().ruleVersion()).update();
        }
    }

    void overrideWithDenial(UUID claim, Breakdown prior) {
        var decisions = prior.lines().stream().map(line -> new LineDecision(
            line.lineNumber(), line.policyId(), line.policyRevision(), line.enrollmentId(), line.authorizationRequired(),
            AdjudicationEngine.deny(line.amounts().billed(), "ANALYST_OVERRIDE_DENIAL"))).toList();
        save(claim, new Breakdown(Status.DENIED, decisions, prior.billed(), ZERO, ZERO, ZERO, prior.billed()), true);
    }

    Breakdown latest(UUID claim) {
        return db.sql("""
            SELECT breakdown::text FROM adjudication_results WHERE claim_id = :claim
            ORDER BY final_decision DESC, created_at DESC, id DESC LIMIT 1
            """).param("claim", claim).query(String.class).optional().map(value -> {
                try {
                    return json.readValue(value, Breakdown.class);
                } catch (JsonProcessingException exception) {
                    throw new IllegalStateException("Stored adjudication could not be read.", exception);
                }
            }).orElse(null);
    }

    boolean equivalent(Breakdown before, Breakdown after) {
        if (before == null || before.outcome() != after.outcome() || before.lines().size() != after.lines().size()) {
            return false;
        }
        for (int index = 0; index < before.lines().size(); index++) {
            var left = before.lines().get(index);
            var right = after.lines().get(index);
            if (!java.util.Objects.equals(left.policyId(), right.policyId())
                || !java.util.Objects.equals(left.policyRevision(), right.policyRevision())
                || !java.util.Objects.equals(left.enrollmentId(), right.enrollmentId())
                || left.authorizationRequired() != right.authorizationRequired()
                || !left.amounts().equals(right.amounts())) {
                return false;
            }
        }
        return true;
    }

    private String encode(Breakdown result) {
        try {
            return json.writeValueAsString(result);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Adjudication could not be stored.", exception);
        }
    }

    private static LineDecision decision(Line line, EligibilityService.Terms terms, AdjudicationEngine.Decision amounts) {
        return new LineDecision(line.lineNumber(), terms == null ? null : terms.policyId(),
            terms == null ? null : terms.revision(), terms == null ? null : terms.enrollmentId(), Boolean.TRUE.equals(terms == null ? null : terms.authorizationRequired()), amounts);
    }

    private static BigDecimal sum(List<LineDecision> lines, java.util.function.Function<AdjudicationEngine.Decision, BigDecimal> field) {
        return lines.stream().map(line -> field.apply(line.amounts())).reduce(ZERO, BigDecimal::add);
    }

    private record BenefitYear(UUID enrollment, int year) {}
    private record Benefit(BenefitYear balance, String procedureCode) {}
    private record Used(BigDecimal deductible, BigDecimal patient) {}
}
