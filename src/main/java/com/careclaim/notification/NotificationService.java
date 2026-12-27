package com.careclaim.notification;

import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class NotificationService {
    private final JdbcClient db;

    public NotificationService(JdbcClient db) { this.db = db; }

    public void claim(UUID id, String status, String category, String eventKey) {
        publish("""
            SELECT m.user_id FROM claims c JOIN members m ON m.id = c.member_id WHERE c.id = :id
            UNION SELECT u.user_id FROM claims c JOIN provider_users u ON u.provider_id = c.provider_id WHERE c.id = :id
            """, id, category, "Claim status: " + status, eventKey);
    }

    public void authorization(UUID id, String status) {
        publish("""
            SELECT m.user_id FROM prior_authorizations a JOIN members m ON m.id = a.member_id WHERE a.id = :id
            UNION SELECT u.user_id FROM prior_authorizations a JOIN provider_users u ON u.provider_id = a.provider_id
                WHERE a.id = :id
            """, id, "AUTHORIZATION", "Authorization status: " + status, UUID.randomUUID().toString());
    }

    public void appeal(UUID id, String status) {
        publish("SELECT filed_by AS user_id FROM appeals WHERE id = :id", id,
            "APPEAL", "Appeal status: " + status, UUID.randomUUID().toString());
    }

    private void publish(String recipients, UUID id, String category, String message, String eventKey) {
        db.sql("""
            INSERT INTO notifications (user_id, category, resource_id, message, dedupe_key)
            SELECT recipient.user_id, :category, :id, :message, :event FROM (
            """ + recipients + """
            ) recipient LEFT JOIN notification_preferences p ON p.user_id = recipient.user_id AND p.category = :category
            WHERE recipient.user_id IS NOT NULL AND COALESCE(p.enabled, true)
            ON CONFLICT (user_id, dedupe_key) DO NOTHING
            """).param("id", id).param("category", category).param("message", message)
            .param("event", eventKey).update();
    }
}
