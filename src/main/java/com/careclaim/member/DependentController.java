package com.careclaim.member;

import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/members")
class DependentController {
    private final JdbcClient db;

    DependentController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping("/me/dependents")
    @PreAuthorize("hasRole('MEMBER')")
    List<Dependent> own(@AuthenticationPrincipal Jwt jwt) {
        UUID member = db.sql("SELECT id FROM members WHERE user_id = :user")
            .param("user", UUID.fromString(jwt.getSubject())).query(UUID.class).optional()
            .orElseThrow(DependentController::missing);
        return list(member);
    }

    @GetMapping("/{id}/dependents")
    @PreAuthorize("hasRole('ADMIN')")
    List<Dependent> list(@PathVariable UUID id) {
        return db.sql("""
            SELECT m.id, m.member_number, m.given_name, m.family_name, d.relationship
            FROM dependents d JOIN members m ON m.id = d.member_id
            WHERE d.subscriber_id = :id ORDER BY m.family_name, m.given_name, m.id
            """).param("id", id).query(Dependent.class).list();
    }

    @PostMapping("/{id}/dependents")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    void assign(@PathVariable UUID id, @Valid @RequestBody Link input) {
        if (id.equals(input.memberId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A member cannot be their own dependent.");
        }
        db.sql("LOCK TABLE dependents IN SHARE ROW EXCLUSIVE MODE").update();
        var ids = db.sql("SELECT id FROM members WHERE id IN (:subscriber, :dependent)")
            .param("subscriber", id).param("dependent", input.memberId()).query(UUID.class).list();
        if (ids.size() != 2) {
            throw missing();
        }
        boolean incompatible = db.sql("""
            SELECT EXISTS (SELECT 1 FROM dependents
                WHERE member_id IN (:subscriber, :dependent) OR subscriber_id = :dependent)
            """).param("subscriber", id).param("dependent", input.memberId()).query(Boolean.class).single();
        if (incompatible) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "The member conflicts with an existing subscriber or dependent relationship.");
        }
        db.sql("INSERT INTO dependents (member_id, subscriber_id, relationship) VALUES (:dependent, :subscriber, :relationship)")
            .param("dependent", input.memberId()).param("subscriber", id)
            .param("relationship", input.relationship().strip()).update();
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Member not found.");
    }

    record Dependent(UUID id, String memberNumber, String givenName, String familyName, String relationship) {}
    record Link(@NotNull UUID memberId, @NotBlank @Size(max=30) String relationship) {}
}
