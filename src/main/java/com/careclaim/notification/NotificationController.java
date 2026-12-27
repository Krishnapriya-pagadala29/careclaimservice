package com.careclaim.notification;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/notifications")
class NotificationController {
    private final JdbcClient db;

    NotificationController(JdbcClient db) { this.db = db; }

    @GetMapping
    Inbox list(@AuthenticationPrincipal Jwt jwt, @RequestParam(defaultValue = "false") boolean unread) {
        UUID actor = actor(jwt);
        List<Message> messages = db.sql("""
            SELECT id, category, resource_id, message, created_at, read_at
            FROM notifications WHERE user_id = :actor AND (:unread = false OR read_at IS NULL)
            ORDER BY created_at DESC, id DESC LIMIT 100
            """).param("actor", actor).param("unread", unread).query(Message.class).list();
        long totalUnread = db.sql("SELECT count(*) FROM notifications WHERE user_id = :actor AND read_at IS NULL")
            .param("actor", actor).query(Long.class).single();
        return new Inbox(messages, totalUnread);
    }

    @PutMapping("/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void markRead(@PathVariable long id, @AuthenticationPrincipal Jwt jwt) {
        if (db.sql("""
            UPDATE notifications SET read_at = COALESCE(read_at, CURRENT_TIMESTAMP) WHERE id = :id AND user_id = :actor
            """).param("id", id).param("actor", actor(jwt)).update() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Notification not found.");
        }
    }

    @GetMapping("/preferences")
    List<Preference> preferences(@AuthenticationPrincipal Jwt jwt) {
        UUID actor = actor(jwt);
        return java.util.Arrays.stream(Category.values()).map(category -> new Preference(category,
            db.sql("SELECT enabled FROM notification_preferences WHERE user_id = :actor AND category = :category")
                .param("actor", actor).param("category", category.name()).query(Boolean.class).optional().orElse(true)))
            .toList();
    }

    @PutMapping("/preferences/{category}")
    Preference preference(@PathVariable Category category, @Valid @RequestBody Option input, @AuthenticationPrincipal Jwt jwt) {
        db.sql("""
            INSERT INTO notification_preferences (user_id, category, enabled) VALUES (:actor, :category, :enabled)
            ON CONFLICT (user_id, category) DO UPDATE SET enabled = EXCLUDED.enabled
            """).param("actor", actor(jwt)).param("category", category.name()).param("enabled", input.enabled()).update();
        return new Preference(category, input.enabled());
    }

    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }
    enum Category { CLAIM, AUTHORIZATION, PAYMENT, APPEAL, REMINDER }
    record Option(@NotNull Boolean enabled) {}
    record Preference(Category category, boolean enabled) {}
    record Message(long id, String category, UUID resourceId, String message, OffsetDateTime createdAt, OffsetDateTime readAt) {}
    record Inbox(List<Message> messages, long unread) {}
}
