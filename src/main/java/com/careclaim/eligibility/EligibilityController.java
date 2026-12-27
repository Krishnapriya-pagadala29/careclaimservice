package com.careclaim.eligibility;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
@RequestMapping("/api/eligibility")
@PreAuthorize("hasRole('PROVIDER')")
class EligibilityController {
    private final EligibilityService eligibility;
    private final JdbcClient db;
    private final ObjectMapper json;

    EligibilityController(EligibilityService eligibility, JdbcClient db, ObjectMapper json) {
        this.eligibility = eligibility;
        this.db = db;
        this.json = json;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    View verify(@Valid @RequestBody Request request, @AuthenticationPrincipal Jwt jwt) throws JsonProcessingException {
        UUID actor = UUID.fromString(jwt.getSubject());
        eligibility.requireProviderAccess(actor, request.providerId());
        var result = eligibility.evaluate(request.memberNumber(), request.providerId(),
            request.serviceDate(), request.procedureCode());
        UUID id = UUID.randomUUID();
        OffsetDateTime checked = OffsetDateTime.now(ZoneOffset.UTC);
        var view = new View(id, checked, request.memberNumber(), request.providerId(), request.procedureCode(),
            request.serviceDate(), result.eligible(), result.reason(), result.terms());
        db.sql("""
            INSERT INTO eligibility_checks (id, checked_at, checked_by, member_number, provider_id,
                service_date, procedure_code, eligible, result)
            VALUES (:id, :checked, :actor, :member, :provider, :date, :code, :eligible, CAST(:result AS jsonb))
            """).param("id", id).param("checked", checked).param("actor", actor)
            .param("member", request.memberNumber()).param("provider", request.providerId())
            .param("date", request.serviceDate()).param("code", request.procedureCode())
            .param("eligible", result.eligible()).param("result", json.writeValueAsString(view)).update();
        return view;
    }

    @GetMapping
    List<View> history(@RequestParam UUID providerId, @RequestParam(defaultValue = "0") int offset,
                       @AuthenticationPrincipal Jwt jwt) {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Offset must be nonnegative.");
        }
        eligibility.requireProviderAccess(UUID.fromString(jwt.getSubject()), providerId);
        return db.sql("""
            SELECT result::text FROM eligibility_checks WHERE provider_id = :id
            ORDER BY checked_at DESC, id LIMIT 50 OFFSET :offset
            """).param("id", providerId).param("offset", offset).query(String.class).list()
            .stream().map(this::read).toList();
    }

    private View read(String text) {
        try {
            return json.readValue(text, View.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Stored eligibility result is invalid.", exception);
        }
    }

    record Request(@NotBlank @Size(max=30) String memberNumber, @NotNull UUID providerId,
        @NotBlank @Size(max=16) String procedureCode, @NotNull LocalDate serviceDate) {}
    record View(UUID id, OffsetDateTime checkedAt, String memberNumber, UUID providerId, String procedureCode,
        LocalDate serviceDate, boolean eligible, EligibilityService.Reason reason, EligibilityService.Terms terms) {}
}
