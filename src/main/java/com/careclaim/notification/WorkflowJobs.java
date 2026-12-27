package com.careclaim.notification;

import java.util.UUID;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Configuration
@EnableScheduling
class SchedulingConfiguration {}

@Component
class WorkflowJobs {
    private final JdbcClient db;
    private final NotificationService notifications;

    WorkflowJobs(JdbcClient db, NotificationService notifications) {
        this.db = db;
        this.notifications = notifications;
    }

    @Scheduled(initialDelayString = "${CARECLAIM_JOBS_DELAY_MS:30000}", fixedDelayString = "${CARECLAIM_JOBS_INTERVAL_MS:900000}")
    @Transactional
    void process() {
        db.sql("UPDATE policies SET status = 'EXPIRED' WHERE status = 'ACTIVE' AND ends_on < CURRENT_DATE").update();
        var expired = db.sql("""
            UPDATE prior_authorizations SET status = 'EXPIRED'
            WHERE status IN ('APPROVED','PARTIALLY_APPROVED') AND ends_on < CURRENT_DATE RETURNING id
            """).query(UUID.class).list();
        for (UUID id : expired) {
            db.sql("""
                INSERT INTO authorization_status_history (authorization_id, status, reason_code)
                VALUES (:id, 'EXPIRED', 'VALIDITY_ENDED')
                """).param("id", id).update();
            notifications.authorization(id, "EXPIRED");
        }
        db.sql("""
            INSERT INTO notifications (user_id, category, resource_id, message, dedupe_key)
            SELECT q.actor, 'REMINDER', q.id, q.message, 'REMINDER:' || q.id || ':' || CURRENT_DATE
            FROM (
                SELECT analyst_id AS actor, id, 'Assigned claim is overdue' AS message
                FROM claims WHERE status IN ('UNDER_REVIEW','ADJUDICATED') AND submitted_at < CURRENT_TIMESTAMP - INTERVAL '3 days'
                UNION ALL
                SELECT reviewer_id AS actor, id, 'Prior authorization review is overdue' AS message
                FROM prior_authorizations WHERE status = 'UNDER_REVIEW' AND submitted_at < CURRENT_TIMESTAMP - INTERVAL '2 days'
            ) q LEFT JOIN notification_preferences p ON p.user_id = q.actor AND p.category = 'REMINDER'
            WHERE q.actor IS NOT NULL AND COALESCE(p.enabled, true)
            ON CONFLICT (user_id, dedupe_key) DO NOTHING
            """).update();
        db.sql("DELETE FROM login_throttles WHERE window_start < CURRENT_TIMESTAMP - INTERVAL '1 day'").update();
        db.sql("DELETE FROM refresh_sessions WHERE expires_at < CURRENT_TIMESTAMP").update();
    }
}
