package com.careclaim.authorization;

import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthorizationService {
    private final JdbcClient db;

    public AuthorizationService(JdbcClient db) {
        this.db = db;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lock(java.util.List<UUID> ids) {
        for (UUID id : ids) {
            db.sql("SELECT id FROM prior_authorizations WHERE id = :id FOR UPDATE")
                .param("id", id).query(UUID.class).optional();
        }
    }

    public int available(UUID id, UUID member, UUID provider, String code, LocalDate day) {
        if (id == null) {
            return 0;
        }
        return db.sql("""
            SELECT approved_units - consumed_units FROM prior_authorizations
            WHERE id = :id AND member_id = :member AND provider_id = :provider AND procedure_code = :code
              AND :day BETWEEN starts_on AND ends_on AND status IN ('APPROVED', 'PARTIALLY_APPROVED', 'EXPIRED')
            """).param("id", id).param("member", member).param("provider", provider)
            .param("code", code).param("day", day).query(Integer.class).optional().orElse(0);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean consume(UUID id, UUID member, UUID provider, String code, LocalDate day, int units) {
        if (id == null || units < 1) {
            return false;
        }
        return db.sql("""
            UPDATE prior_authorizations SET consumed_units = consumed_units + :units
            WHERE id = :id AND member_id = :member AND provider_id = :provider AND procedure_code = :code
              AND :day BETWEEN starts_on AND ends_on AND status IN ('APPROVED', 'PARTIALLY_APPROVED', 'EXPIRED')
              AND approved_units - consumed_units >= :units
            """).param("id", id).param("member", member).param("provider", provider)
            .param("code", code).param("day", day).param("units", units).update() == 1;
    }
}
