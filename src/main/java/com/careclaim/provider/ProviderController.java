package com.careclaim.provider;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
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
@RequestMapping("/api/providers")
class ProviderController {
    private static final String COLUMNS =
        "p.id, p.provider_number, p.synthetic_npi, p.organization, p.specialty, p.email, p.phone, p.in_network, p.active";
    private final JdbcClient db;

    ProviderController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ADMIN', 'CLAIMS_ANALYST', 'MEDICAL_REVIEWER')")
    List<View> list(@RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid offset.");
        }
        return db.sql("SELECT " + COLUMNS + " " + """
             FROM providers p WHERE position(lower(:q) IN lower(p.organization || ' ' || p.provider_number)) > 0
             ORDER BY p.organization, p.id LIMIT 50 OFFSET :offset
             """).param("q", q.isBlank() ? " " : q).param("offset", offset).query(View.class).list();
    }

    @GetMapping("/mine")
    @PreAuthorize("hasRole('PROVIDER')")
    List<View> mine(@AuthenticationPrincipal Jwt jwt) {
        return db.sql("SELECT " + COLUMNS + " " + """
              FROM providers p JOIN provider_users u ON u.provider_id = p.id
              WHERE u.user_id = :id ORDER BY p.organization, p.id
              """).param("id", UUID.fromString(jwt.getSubject())).query(View.class).list();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    View create(@Valid @RequestBody Registration input) {
        UUID id = UUID.randomUUID();
        String number = "P-" + id.toString().substring(0, 18).toUpperCase(Locale.ROOT);
        int changed = db.sql("""
            INSERT INTO providers (id, provider_number, synthetic_npi, organization, specialty, email, phone, in_network, active)
            VALUES (:id, :number, :npi, :name, :specialty, :email, :phone, :network, true)
            ON CONFLICT (synthetic_npi) DO NOTHING
            """).param("id", id).param("number", number).param("npi", input.syntheticNpi())
            .param("name", input.organization().strip()).param("specialty", input.specialty().strip())
            .param("email", input.email()).param("phone", input.phone()).param("network", input.inNetwork()).update();
        if (changed == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This synthetic identifier is already assigned.");
        }
        if (input.userId() != null) {
            attach(id, input.userId());
        }
        return find(id);
    }

    @PutMapping("/{id}/users/{userId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('ADMIN')")
    void link(@PathVariable UUID id, @PathVariable UUID userId) {
        find(id);
        attach(id, userId);
    }

    @PatchMapping("/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    View status(@PathVariable UUID id, @Valid @RequestBody Status input) {
        if (db.sql("UPDATE providers SET active = :active, in_network = :network, version = version + 1 WHERE id = :id")
            .param("active", input.active()).param("network", input.inNetwork()).param("id", id).update() == 0) {
            throw notFound();
        }
        return find(id);
    }

    private void attach(UUID id, UUID userId) {
        boolean providerRole = db.sql("""
            SELECT EXISTS (SELECT 1 FROM user_roles WHERE user_id = :user AND role_name = 'PROVIDER')
            """).param("user", userId).query(Boolean.class).single();
        if (!providerRole) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Select an account with the provider role.");
        }
        db.sql("INSERT INTO provider_users (provider_id, user_id) VALUES (:id, :user) ON CONFLICT DO NOTHING")
            .param("id", id).param("user", userId).update();
    }

    private View find(UUID id) {
        return db.sql("SELECT " + COLUMNS + " FROM providers p WHERE p.id = :id")
            .param("id", id).query(View.class).optional().orElseThrow(ProviderController::notFound);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Provider not found.");
    }

    record Registration(@NotBlank @Pattern(regexp="[0-9]{10}") String syntheticNpi,
        @NotBlank @Size(max=160) String organization, @NotBlank @Size(max=100) String specialty,
        @Email @Size(max=254) String email, @Size(max=30) String phone, boolean inNetwork, UUID userId) {}
    record Status(@NotNull Boolean active, @NotNull Boolean inNetwork) {}
    record View(UUID id, String providerNumber, String syntheticNpi, String organization,
        String specialty, String email, String phone, boolean inNetwork, boolean active) {}
}
