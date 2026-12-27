package com.careclaim.document;

import java.sql.Types;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

interface DocumentStorage {
    void save(UUID id, byte[] bytes);
    byte[] read(UUID id);
}

@Repository
class PostgresDocumentStorage implements DocumentStorage {
    private final JdbcClient db;

    PostgresDocumentStorage(JdbcClient db) { this.db = db; }

    @Override
    public void save(UUID id, byte[] bytes) {
        db.sql("INSERT INTO document_blobs (document_id, bytes) VALUES (:id, :bytes)")
            .param("id", id).param("bytes", bytes, Types.BINARY).update();
    }

    @Override
    public byte[] read(UUID id) {
        return db.sql("SELECT bytes FROM document_blobs WHERE document_id = :id")
            .param("id", id).query((rs, row) -> rs.getBytes(1)).single();
    }
}
