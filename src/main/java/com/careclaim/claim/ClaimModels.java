package com.careclaim.claim;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import com.careclaim.adjudication.AdjudicationEngine;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;

final class ClaimModels {
    private ClaimModels() {}

    enum Status {
        DRAFT, SUBMITTED, VALIDATED, UNDER_REVIEW, ADJUDICATED, APPROVED, PARTIALLY_APPROVED, DENIED,
        VALIDATION_FAILED, PENDING_INFORMATION, PAYMENT_PENDING, PAID, APPEALED, CANCELLED
    }

    enum ClaimType { PROFESSIONAL, INSTITUTIONAL, PHARMACY }

    record Draft(@NotBlank @Size(max=30) String memberNumber, @NotNull UUID providerId,
        @NotNull ClaimType claimType, @NotEmpty @Size(max=50) List<@NotNull @Valid LineInput> lines) {}

    record LineInput(@NotBlank @Size(max=16) String procedureCode, @NotBlank @Size(max=16) String diagnosisCode,
        @NotNull @PastOrPresent LocalDate serviceDate, @Min(1) @Max(10000) int units,
        @NotNull @Positive @Digits(integer=12, fraction=2) BigDecimal billed, UUID authorizationId) {}

    record Header(UUID id, UUID memberId, String memberNumber, UUID providerId, String claimType, String status,
        UUID analystId, OffsetDateTime submittedAt, OffsetDateTime createdAt, long version, BigDecimal billed) {}

    record Line(int lineNumber, String procedureCode, String diagnosisCode, LocalDate serviceDate, int units,
        BigDecimal billed, UUID authorizationId) {}

    record Event(String status, String reasonCode, String note, OffsetDateTime changedAt) {}

    record LineDecision(int lineNumber, UUID policyId, Integer policyRevision, UUID enrollmentId, boolean authorizationRequired,
        AdjudicationEngine.Decision amounts) {}

    record Breakdown(Status outcome, List<LineDecision> lines, BigDecimal billed, BigDecimal allowed,
        BigDecimal patientResponsibility, BigDecimal insurancePayable, BigDecimal denied) {}

    record Detail(Header claim, List<Line> lines, List<Event> history, Breakdown adjudication) {}

    record Note(@NotBlank @Size(max=2000) String note) {}
}
