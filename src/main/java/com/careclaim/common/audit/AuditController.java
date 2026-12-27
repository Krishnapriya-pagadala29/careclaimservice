package com.careclaim.common.audit;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/audit")
@PreAuthorize("hasAnyRole('ADMIN','AUDITOR')")
class AuditController {
    private final JdbcClient db;

    AuditController(JdbcClient db) { this.db = db; }

    @GetMapping
    List<Entry> list(@RequestParam(required = false) String resourceType,
        @RequestParam(defaultValue = "0") int offset) {
        if (offset < 0) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Offset must be nonnegative.");
        String filter = resourceType == null ? "" : " WHERE resource_type = :type";
        var statement = db.sql("""
            SELECT id, occurred_at, actor_reference, action, resource_type, resource_reference FROM audit_logs
            """ + filter + " ORDER BY occurred_at DESC, id DESC LIMIT 100 OFFSET :offset").param("offset", offset);
        if (resourceType != null) statement = statement.param("type", resourceType);
        return statement.query(Entry.class).list();
    }

    record Entry(long id, OffsetDateTime occurredAt, String actorReference, String action,
                 String resourceType, String resourceReference) {}
}
