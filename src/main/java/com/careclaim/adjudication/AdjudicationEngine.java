package com.careclaim.adjudication;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

public final class AdjudicationEngine {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final String RULE_VERSION = "DEMO_COST_SHARE_V1";

    private AdjudicationEngine() {}

    public static Decision calculate(Line line, Terms terms) {
        BigDecimal billed = money(line.billed());
        if (line.units() < 1) {
            throw new IllegalArgumentException("Service units must be positive.");
        }
        BigDecimal allowed = billed.min(money(terms.allowedPerUnit().multiply(BigDecimal.valueOf(line.units()))));
        BigDecimal outOfPocket = money(terms.outOfPocketRemaining());
        BigDecimal deductible;
        BigDecimal copay;
        if (terms.order() == Order.COPAY_FIRST) {
            copay = money(terms.copayment()).min(allowed).min(outOfPocket);
            deductible = money(terms.deductibleRemaining()).min(allowed.subtract(copay))
                .min(outOfPocket.subtract(copay));
        } else {
            deductible = money(terms.deductibleRemaining()).min(allowed).min(outOfPocket);
            copay = money(terms.copayment()).min(allowed.subtract(deductible))
                .min(outOfPocket.subtract(deductible));
        }
              BigDecimal coinsurance = money(allowed.subtract(deductible).subtract(copay).multiply(ratio(terms.coinsurance())))
            .min(outOfPocket.subtract(deductible).subtract(copay));
        BigDecimal patient = deductible.add(copay).add(coinsurance);
        BigDecimal payableBeforeLimit = allowed.subtract(patient);
        BigDecimal insurer = terms.benefitRemaining() == null ? payableBeforeLimit
            : payableBeforeLimit.min(money(terms.benefitRemaining()));
        BigDecimal denied = payableBeforeLimit.subtract(insurer);
        String reason = denied.signum() > 0 ? "BENEFIT_LIMIT_APPLIED" : "COVERED";
        return new Decision(billed, allowed, billed.subtract(allowed), deductible, copay,
            coinsurance, patient, insurer, denied, reason, RULE_VERSION + "_" + terms.order().name());
    }

    public static Decision deny(BigDecimal billedAmount, String reason) {
        BigDecimal billed = money(billedAmount);
        return new Decision(billed, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, ZERO, billed,
            Objects.requireNonNull(reason), RULE_VERSION);
    }

    private static BigDecimal ratio(BigDecimal amount) {
        if (amount.signum() < 0 || amount.compareTo(BigDecimal.ONE) > 0) {
            throw new IllegalArgumentException("Coinsurance must be between zero and one.");
        }
        return amount;
    }

    private static BigDecimal money(BigDecimal amount) {
        if (amount.signum() < 0) {
            throw new IllegalArgumentException("Monetary inputs must be nonnegative.");
        }
        return amount.setScale(2, RoundingMode.HALF_UP);
    }

    public enum Order { DEDUCTIBLE_FIRST, COPAY_FIRST }

    public record Line(int units, BigDecimal billed) {}
    public record Terms(BigDecimal allowedPerUnit, BigDecimal deductibleRemaining, BigDecimal copayment,
        BigDecimal coinsurance, BigDecimal outOfPocketRemaining, BigDecimal benefitRemaining, Order order) {

        public Terms(BigDecimal allowedPerUnit, BigDecimal deductibleRemaining, BigDecimal copayment,
                     BigDecimal coinsurance, BigDecimal outOfPocketRemaining, BigDecimal benefitRemaining) {
            this(allowedPerUnit, deductibleRemaining, copayment, coinsurance, outOfPocketRemaining, benefitRemaining,
                Order.DEDUCTIBLE_FIRST);
        }
    }
    public record Decision(BigDecimal billed, BigDecimal allowed, BigDecimal contractualAdjustment,
        BigDecimal deductible, BigDecimal copayment, BigDecimal coinsurance, BigDecimal patientResponsibility,
        BigDecimal insurancePayable, BigDecimal denied, String reason, String ruleVersion) {}
}
