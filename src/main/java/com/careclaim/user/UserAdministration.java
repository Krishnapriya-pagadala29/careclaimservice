package com.careclaim.user;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/users")
public class UserAdministration {
    private final JdbcClient db;
    private final PasswordEncoder passwords;

    public UserAdministration(JdbcClient db, PasswordEncoder passwords) {
        this.db = db;
        this.passwords = passwords;
    }

    @GetMapping("/me")
    public Profile me(@AuthenticationPrincipal Jwt jwt) {
        return profile(UUID.fromString(jwt.getSubject()));
    }

    @GetMapping
    @PreAuthorize("hasRole('ADMIN')")
    public List<Profile> list(@RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Offset must be nonnegative.");
        }
        return db.sql("""
            SELECT id, email, display_name, active FROM users ORDER BY email LIMIT 50 OFFSET :offset
            """).param("offset", offset).query(Profile.class).list();
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Profile create(@Valid @RequestBody NewAccount input, @AuthenticationPrincipal Jwt actor) {
        UUID id = insert(input);
        audit(actor, id, "USER_CREATED");
        return profile(id);
    }

    @PatchMapping("/{id}/active")
    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public Profile status(@PathVariable UUID id, @Valid @RequestBody Status input, @AuthenticationPrincipal Jwt actor) {
        if (id.toString().equals(actor.getSubject()) && !input.active()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "You cannot deactivate your own account.");
        }
        if (db.sql("""
            UPDATE users SET active = :active, token_version = token_version + 1
            WHERE id = :id AND active <> :active
            """).param("id", id).param("active", input.active()).update() > 0) {
            revokeSessions(id);
            audit(actor, id, input.active() ? "USER_ACTIVATED" : "USER_DEACTIVATED");
        }
        return profile(id);
    }

    @PostMapping("/me/password")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void changePassword(@AuthenticationPrincipal Jwt actor, @Valid @RequestBody PasswordChange input) {
        UUID id = UUID.fromString(actor.getSubject());
        String currentHash = db.sql("SELECT password_hash FROM users WHERE id = :id AND active FOR UPDATE")
            .param("id", id).query(String.class).optional().orElseThrow(UserAdministration::notFound);
        if (!passwords.matches(input.current(), currentHash)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "The current password is incorrect.");
        }
        db.sql("UPDATE users SET password_hash = :hash, token_version = token_version + 1 WHERE id = :id")
            .param("hash", encode(input.replacement())).param("id", id).update();
        revokeSessions(id);
        audit(actor, id, "PASSWORD_CHANGED");
    }

    @Transactional
    public void bootstrap(String email, String password) {
        if (email.isBlank() && password.isBlank()) {
            return;
        }
        if (email.isBlank() || password.isBlank()) {
            throw new IllegalStateException("Configure both bootstrap administrator variables.");
        }
        db.sql("LOCK TABLE users IN SHARE ROW EXCLUSIVE MODE").update();
        if (!db.sql("SELECT EXISTS (SELECT 1 FROM user_roles WHERE role_name = 'ADMIN')")
                .query(Boolean.class).single()) {
            insert(new NewAccount(email, "CareClaim Administrator", password, List.of(Role.ADMIN)));
        }
    }

    private UUID insert(NewAccount input) {
        String email = input.email().strip().toLowerCase(Locale.ROOT);
        UUID id = UUID.randomUUID();
        int inserted = db.sql("""
            INSERT INTO users (id, email, display_name, password_hash)
            VALUES (:id, :email, :name, :hash) ON CONFLICT (email) DO NOTHING
            """).param("id", id).param("email", email).param("name", input.displayName().strip())
            .param("hash", encode(input.password())).update();
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An account already uses this address.");
        }
        for (Role role : input.roles().stream().distinct().toList()) {
            db.sql("INSERT INTO user_roles (user_id, role_name) VALUES (:id, :role)")
                .param("id", id).param("role", role.name()).update();
        }
        return id;
    }

    private String encode(String password) {
        int length = password.getBytes(StandardCharsets.UTF_8).length;
        if (length < 12 || length > 72) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must contain 12 to 72 UTF-8 bytes.");
        }
        return passwords.encode(password);
    }

    private Profile profile(UUID id) {
        return db.sql("SELECT id, email, display_name, active FROM users WHERE id = :id")
            .param("id", id).query(Profile.class).optional().orElseThrow(UserAdministration::notFound);
    }

    private void revokeSessions(UUID id) {
        db.sql("UPDATE refresh_sessions SET revoked_at = CURRENT_TIMESTAMP WHERE user_id = :id AND revoked_at IS NULL")
            .param("id", id).update();
    }

    private void audit(Jwt actor, UUID id, String action) {
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, :action, 'USER', :id)
            """).param("actor", actor.getSubject()).param("action", action).param("id", id.toString()).update();
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Account not found.");
    }

    public enum Role { ADMIN, MEMBER, PROVIDER, CLAIMS_ANALYST, MEDICAL_REVIEWER, PAYMENT_ANALYST, AUDITOR }
    public record Profile(UUID id, String email, String displayName, boolean active) {}
    public record Status(@jakarta.validation.constraints.NotNull Boolean active) {}
    public record NewAccount(@NotBlank @Email @Size(max = 254) String email,
                             @NotBlank @Size(max = 120) String displayName,
                             @NotBlank @Size(min = 12, max = 72) String password,
                             @NotEmpty List<@jakarta.validation.constraints.NotNull Role> roles) {}
    public record PasswordChange(@NotBlank @Size(max = 72) String current,
                                 @NotBlank @Size(min = 12, max = 72) String replacement) {}
}

@Configuration
class BootstrapAdministrator {
    @Bean
    ApplicationRunner createAdministrator(UserAdministration users,
        @Value("${BOOTSTRAP_ADMIN_EMAIL:}") String email,
        @Value("${BOOTSTRAP_ADMIN_PASSWORD:}") String password) {
        return args -> users.bootstrap(email, password);
    }
}
