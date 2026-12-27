package com.careclaim.policy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import com.careclaim.adjudication.AdjudicationEngine.Order;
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
@RequestMapping("/api/policies")
class PolicyController {
    private static final String FIELDS =
        "p.id, p.policy_code, p.revision, p.name, p.starts_on, p.ends_on, p.status, p.annual_deductible, p.out_of_pocket_max, p.cost_share_order";
    private final JdbcClient db;

    PolicyController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'CLAIMS_ANALYST', 'MEDICAL_REVIEWER')")
    List<Policy> list(@RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Offset must be nonnegative.");
        }
        return db.sql("SELECT " + FIELDS + " FROM policies p ORDER BY p.policy_code, p.revision DESC LIMIT 50 OFFSET :offset")
            .param("offset", offset).query(Policy.class).list();
    }

    @GetMapping("/{id}/benefits")
    @PreAuthorize("hasAnyRole('ADMIN', 'CLAIMS_ANALYST', 'MEDICAL_REVIEWER')")
    List<Benefit> benefits(@PathVariable UUID id) {
        find(id);
        return readBenefits(id);
    }

    @GetMapping("/mine")
    @PreAuthorize("hasRole('MEMBER')")
    List<Coverage> ownCoverage(@AuthenticationPrincipal Jwt jwt) {
        return db.sql("""
            SELECT e.id, e.policy_id, p.name, e.starts_on, e.ends_on, p.status
            FROM member_policies e JOIN members m ON m.id = e.member_id JOIN policies p ON p.id = e.policy_id
            WHERE m.user_id = :user
            ORDER BY e.starts_on DESC, e.id
            """).param("user", UUID.fromString(jwt.getSubject())).query(Coverage.class).list();
    }

    @GetMapping("/mine/{enrollment}/benefits")
    @PreAuthorize("hasRole('MEMBER')")
    List<Benefit> ownBenefits(@PathVariable UUID enrollment, @AuthenticationPrincipal Jwt jwt) {
        UUID policyId = db.sql("""
            SELECT e.policy_id FROM member_policies e JOIN members m ON m.id = e.member_id
            WHERE e.id = :id AND m.user_id = :user
            """).param("id", enrollment).param("user", UUID.fromString(jwt.getSubject()))
            .query(UUID.class).optional().orElseThrow(PolicyController::missing);
        return readBenefits(policyId);
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    Policy create(@Valid @RequestBody Draft input) {
        dates(input.startsOn(), input.endsOn());
        UUID id = UUID.randomUUID();
        int changed = db.sql("""
            INSERT INTO policies (id, policy_code, revision, name, starts_on, ends_on, status,
                annual_deductible, out_of_pocket_max, cost_share_order)
            VALUES (:id, :code, :revision, :name, :starts, :ends, 'DRAFT', :deductible, :maximum, :ordering)
            ON CONFLICT (policy_code, revision) DO NOTHING
            """).param("id", id).param("code", input.policyCode()).param("revision", input.revision())
            .param("name", input.name()).param("starts", input.startsOn()).param("ends", input.endsOn())
            .param("deductible", input.annualDeductible()).param("maximum", input.outOfPocketMax())
            .param("ordering", (input.costShareOrder() == null ? Order.DEDUCTIBLE_FIRST : input.costShareOrder()).name()).update();
        if (changed == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This policy revision already exists.");
        }
        return find(id);
    }

    @PutMapping("/{id}/benefits/{code}")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    void benefit(@PathVariable UUID id, @PathVariable String code, @Valid @RequestBody BenefitTerms input) {
        String status = db.sql("SELECT status FROM policies WHERE id = :id FOR UPDATE").param("id", id)
            .query(String.class).optional().orElseThrow(PolicyController::missing);
        if (!status.equals("DRAFT")) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Create a new revision to change published benefits.");
        }
        if (!db.sql("SELECT EXISTS (SELECT 1 FROM procedure_codes WHERE code = :code)")
                .param("code", code).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown procedure code.");
        }
        db.sql("""
            INSERT INTO policy_benefits (policy_id, procedure_code, category, covered, in_network_only,
                authorization_required, allowed_per_unit, copayment, coinsurance, annual_payable_limit)
            VALUES (:id, :code, :category, :covered, :network, :auth, :allowed, :copay, :coinsurance, :limit)
            ON CONFLICT (policy_id, procedure_code) DO UPDATE SET category = EXCLUDED.category,
                covered = EXCLUDED.covered, in_network_only = EXCLUDED.in_network_only,
                authorization_required = EXCLUDED.authorization_required, allowed_per_unit = EXCLUDED.allowed_per_unit,
                copayment = EXCLUDED.copayment, coinsurance = EXCLUDED.coinsurance,
                annual_payable_limit = EXCLUDED.annual_payable_limit
            """).param("id", id).param("code", code).param("category", input.category())
            .param("covered", input.covered()).param("network", input.inNetworkOnly())
            .param("auth", input.authorizationRequired()).param("allowed", input.allowedPerUnit())
            .param("copay", input.copayment()).param("coinsurance", input.coinsurance())
            .param("limit", input.annualPayableLimit()).update();
    }

    @PostMapping("/{id}/activate")
    @PreAuthorize("hasRole('ADMIN')")
    Policy activate(@PathVariable UUID id) {
        if (db.sql("""
                UPDATE policies p SET status = 'ACTIVE' WHERE p.id = :id AND p.status = 'DRAFT'
                AND EXISTS (SELECT 1 FROM policy_benefits b WHERE b.policy_id = p.id)
                """).param("id", id).update() == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Activation requires a draft with benefits.");
        }
        return find(id);
    }

    @PostMapping("/{id}/enrollments")
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    Coverage enroll(@PathVariable UUID id, @Valid @RequestBody Assignment input) {
        dates(input.startsOn(), input.endsOn());
        Policy policy = find(id);
        if (!policy.status().equals("ACTIVE") || input.startsOn().isBefore(policy.startsOn())
            || input.endsOn().isAfter(policy.endsOn())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Enrollment dates must fall within an active policy.");
        }
        db.sql("SELECT id FROM members WHERE id = :member FOR UPDATE").param("member", input.memberId())
            .query(UUID.class).optional().orElseThrow(PolicyController::missing);
        boolean overlaps = db.sql("""
            SELECT EXISTS (SELECT 1 FROM member_policies
            WHERE member_id = :member AND starts_on <= :ends AND ends_on >= :starts)
            """).param("member", input.memberId()).param("starts", input.startsOn()).param("ends", input.endsOn())
            .query(Boolean.class).single();
        if (overlaps) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The member already has coverage within those dates.");
        }
        UUID enrollment = UUID.randomUUID();
        db.sql("""
            INSERT INTO member_policies (id, member_id, policy_id, starts_on, ends_on)
            VALUES (:id, :member, :policy, :starts, :ends)
            """).param("id", enrollment).param("member", input.memberId()).param("policy", id)
            .param("starts", input.startsOn()).param("ends", input.endsOn()).update();
        return new Coverage(enrollment, id, policy.name(), input.startsOn(), input.endsOn(), policy.status());
    }

    private Policy find(UUID id) {
        return db.sql("SELECT " + FIELDS + " FROM policies p WHERE p.id = :id").param("id", id)
            .query(Policy.class).optional().orElseThrow(PolicyController::missing);
    }

    private List<Benefit> readBenefits(UUID id) {
        return db.sql("""
            SELECT procedure_code, category, covered, in_network_only, authorization_required, allowed_per_unit,
                copayment, coinsurance, annual_payable_limit
            FROM policy_benefits WHERE policy_id = :id ORDER BY category, procedure_code
            """).param("id", id).query(Benefit.class).list();
    }

    private static void dates(LocalDate startsOn, LocalDate endsOn) {
        if (endsOn.isBefore(startsOn)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "End date must be on or after the start date.");
        }
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Coverage record not found.");
    }

    record Draft(@NotBlank @Size(max=30) String policyCode, @Positive int revision,
        @NotBlank @Size(max=150) String name, @NotNull LocalDate startsOn, @NotNull LocalDate endsOn,
        @NotNull @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal annualDeductible,
        @NotNull @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal outOfPocketMax, Order costShareOrder) {}
    record BenefitTerms(@NotBlank @Size(max=60) String category, boolean covered, boolean inNetworkOnly,
        boolean authorizationRequired,
        @NotNull @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal allowedPerUnit,
        @NotNull @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal copayment,
        @NotNull @DecimalMin("0") @DecimalMax("1") @Digits(integer=1, fraction=4) BigDecimal coinsurance,
        @PositiveOrZero @Digits(integer=12, fraction=2) BigDecimal annualPayableLimit) {}
    record Policy(UUID id, String policyCode, int revision, String name, LocalDate startsOn,
        LocalDate endsOn, String status, BigDecimal annualDeductible, BigDecimal outOfPocketMax, String costShareOrder) {}
    record Assignment(@NotNull UUID memberId, @NotNull LocalDate startsOn, @NotNull LocalDate endsOn) {}
    record Coverage(UUID id, UUID policyId, String name, LocalDate startsOn, LocalDate endsOn, String status) {}
    record Benefit(String procedureCode, String category, boolean covered, boolean inNetworkOnly,
        boolean authorizationRequired, BigDecimal allowedPerUnit, BigDecimal copayment,
        BigDecimal coinsurance, BigDecimal annualPayableLimit) {}
}
