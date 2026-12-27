package com.careclaim.adjudication;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class AdjudicationEngineTest {
    @Test
    void reconcilesContractualAdjustmentAndMemberCostSharing() {
        var result = AdjudicationEngine.calculate(new AdjudicationEngine.Line(1, amount("1000")),
            new AdjudicationEngine.Terms(amount("800"), amount("100"), amount("20"), amount("0.20"),
                amount("1000"), null));

        assertThat(result.contractualAdjustment()).isEqualByComparingTo("200.00");
        assertThat(result.deductible()).isEqualByComparingTo("100.00");
        assertThat(result.copayment()).isEqualByComparingTo("20.00");
        assertThat(result.coinsurance()).isEqualByComparingTo("136.00");
        assertThat(result.patientResponsibility()).isEqualByComparingTo("256.00");
        assertThat(result.insurancePayable()).isEqualByComparingTo("544.00");
        assertReconciles(result);
    }

    @Test
    void capsPatientCostAndTracksDeniedAmountSeparately() {
        var result = AdjudicationEngine.calculate(new AdjudicationEngine.Line(2, amount("200")),
            new AdjudicationEngine.Terms(amount("75"), amount("100"), amount("20"), amount("0.20"),
                amount("10"), amount("50")));

        assertThat(result.patientResponsibility()).isEqualByComparingTo("10.00");
        assertThat(result.insurancePayable()).isEqualByComparingTo("50.00");
        assertThat(result.denied()).isEqualByComparingTo("90.00");
        assertThat(result.reason()).isEqualTo("BENEFIT_LIMIT_APPLIED");
        assertReconciles(result);
    }

    @Test
    void roundsHalfCentCoinsuranceWithoutLosingCents() {
        var result = AdjudicationEngine.calculate(new AdjudicationEngine.Line(1, amount("0.05")),
            new AdjudicationEngine.Terms(amount("0.05"), amount("0"), amount("0"), amount("0.10"),
                amount("100"), null));
        assertThat(result.coinsurance()).isEqualByComparingTo("0.01");
        assertReconciles(result);
    }

    @Test
    void deniesAnIneligibleServiceWithoutChargingTheMember() {
        var result = AdjudicationEngine.deny(amount("50"), "NO_ACTIVE_COVERAGE");
        assertThat(result.denied()).isEqualByComparingTo("50.00");
        assertThat(result.patientResponsibility()).isZero();
        assertReconciles(result);
    }

    @Test
    void appliesTheSelectedCostSharingOrderWhenTheOutOfPocketCapBinds() {
        var result = AdjudicationEngine.calculate(new AdjudicationEngine.Line(1, amount("100")),
            new AdjudicationEngine.Terms(amount("100"), amount("80"), amount("20"), amount("0.20"),
                amount("15"), null, AdjudicationEngine.Order.COPAY_FIRST));
        assertThat(result.copayment()).isEqualByComparingTo("15.00");
        assertThat(result.deductible()).isZero();
        assertThat(result.insurancePayable()).isEqualByComparingTo("85.00");
        assertReconciles(result);
    }

    private static void assertReconciles(AdjudicationEngine.Decision result) {
        assertThat(result.contractualAdjustment().add(result.patientResponsibility())
            .add(result.insurancePayable()).add(result.denied())).isEqualByComparingTo(result.billed());
    }

    private static BigDecimal amount(String value) {
        return new BigDecimal(value);
    }
}
