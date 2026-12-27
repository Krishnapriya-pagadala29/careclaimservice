package com.careclaim.document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.http.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/documents")
@PreAuthorize("hasAnyRole('ADMIN','MEMBER','PROVIDER','CLAIMS_ANALYST','MEDICAL_REVIEWER')")
class DocumentController {
    private static final int LIMIT = 5 * 1024 * 1024;
    private static final String FIELDS = """
        SELECT id, claim_id, authorization_id, appeal_id, category, file_name, media_type, size_bytes, uploaded_at
        FROM documents
        """;
    private final JdbcClient db;
    private final DocumentStorage storage;

    DocumentController(JdbcClient db, DocumentStorage storage) {
        this.db = db;
        this.storage = storage;
    }

    @GetMapping
    List<Metadata> list(@RequestParam Kind kind, @RequestParam UUID resourceId, @AuthenticationPrincipal Jwt jwt) {
        requireAccess(kind, resourceId, jwt, false);
        return db.sql(FIELDS + " WHERE " + kind.column + " = :id ORDER BY uploaded_at DESC, id")
            .param("id", resourceId).query(Metadata.class).list();
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    Metadata upload(@RequestParam Kind kind, @RequestParam UUID resourceId, @RequestParam Category category,
                    @RequestParam MultipartFile file, @AuthenticationPrincipal Jwt jwt) throws IOException {
        requireAccess(kind, resourceId, jwt, true);
        if (file.isEmpty() || file.getSize() > LIMIT) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "Select a file no larger than 5 MB.");
        }
        byte[] bytes = file.getBytes();
        if (bytes.length > LIMIT) throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE);
        String mediaType = mediaType(bytes);
        String fileName = safeName(file.getOriginalFilename());
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO documents (id, " + kind.column + """
             , uploaded_by, category, file_name, media_type, size_bytes)
            VALUES (:id, :resource, :actor, :category, :name, :type, :size)
            """).param("id", id).param("resource", resourceId).param("actor", actor(jwt))
            .param("category", category.name()).param("name", fileName).param("type", mediaType)
            .param("size", bytes.length).update();
        storage.save(id, bytes);
        db.sql("""
            INSERT INTO audit_logs (actor_reference, action, resource_type, resource_reference)
            VALUES (:actor, 'DOCUMENT_UPLOADED', 'DOCUMENT', :id)
            """).param("actor", actor(jwt).toString()).param("id", id.toString()).update();
        return metadata(id);
    }

    @GetMapping("/{id}/download")
    ResponseEntity<byte[]> download(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) {
        Metadata metadata = metadata(id);
        if (metadata.claimId() != null) requireAccess(Kind.CLAIM, metadata.claimId(), jwt, false);
        else if (metadata.authorizationId() != null) requireAccess(Kind.AUTHORIZATION, metadata.authorizationId(), jwt, false);
        else requireAccess(Kind.APPEAL, metadata.appealId(), jwt, false);
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(metadata.fileName(), StandardCharsets.UTF_8).build().toString())
            .header("Content-Security-Policy", "sandbox")
            .header("X-Content-Type-Options", "nosniff")
            .cacheControl(CacheControl.noStore())
            .contentType(MediaType.parseMediaType(metadata.mediaType()))
            .body(storage.read(id));
    }

    private Metadata metadata(UUID id) {
        return db.sql(FIELDS + " WHERE id = :id").param("id", id).query(Metadata.class)
            .optional().orElseThrow(DocumentController::missing);
    }

    private void requireAccess(Kind kind, UUID id, Jwt jwt, boolean write) {
        List<String> roles = jwt.getClaimAsStringList("roles");
        String staffRole = kind == Kind.AUTHORIZATION ? "MEDICAL_REVIEWER" : "CLAIMS_ANALYST";
        boolean staff = roles.contains("ADMIN") || roles.contains(staffRole);
        boolean provider = roles.contains("PROVIDER");
        boolean member = roles.contains("MEMBER");
        String conditions = staff && !write ? "TRUE"
            : provider && member ? providerScope() + " OR " + memberScope(kind, write)
            : provider ? providerScope() : member ? memberScope(kind, write) : "FALSE";
        if (write && kind == Kind.APPEAL) conditions = "(" + conditions + ") AND r.filed_by = :actor";
        String query = "SELECT EXISTS (SELECT 1 " + kind.source + " WHERE r.id = :id AND (" + conditions + "))";
        var statement = db.sql(query).param("id", id);
        if (conditions.contains(":actor")) statement = statement.param("actor", actor(jwt));
        if (!statement.query(Boolean.class).single()) throw missing();
    }

    private static String providerScope() {
        return "EXISTS (SELECT 1 FROM provider_users pu WHERE pu.provider_id = x.provider_id AND pu.user_id = :actor)";
    }

    private static String memberScope(Kind kind, boolean write) {
        if (write && kind != Kind.APPEAL) return "FALSE";
        return "(m.user_id = :actor AND x.status <> 'DRAFT')";
    }

    private static String safeName(String input) {
        String name = input == null ? "" : input.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[^a-zA-Z0-9._ -]", "_").strip();
        if (name.isBlank() || name.equals(".") || name.equals("..")) return "document";
        return name.substring(0, Math.min(name.length(), 180));
    }

    private static String mediaType(byte[] bytes) {
        if (startsWith(bytes, new int[] {37, 80, 68, 70, 45})) return "application/pdf";
        if (startsWith(bytes, new int[] {137, 80, 78, 71, 13, 10, 26, 10})) return "image/png";
        if (startsWith(bytes, new int[] {255, 216, 255})) return "image/jpeg";
        throw new ResponseStatusException(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "Upload a PDF, PNG or JPEG.");
    }

    private static boolean startsWith(byte[] bytes, int[] signature) {
        if (bytes.length < signature.length) return false;
        for (int index = 0; index < signature.length; index++) {
            if (Byte.toUnsignedInt(bytes[index]) != signature[index]) return false;
        }
        return true;
    }

    private static UUID actor(Jwt jwt) { return UUID.fromString(jwt.getSubject()); }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "Document or related record not found.");
    }

    enum Kind {
        CLAIM("claim_id", "FROM claims r JOIN claims x ON x.id = r.id JOIN members m ON m.id = x.member_id"),
        AUTHORIZATION("authorization_id", "FROM prior_authorizations r JOIN prior_authorizations x ON x.id = r.id JOIN members m ON m.id = x.member_id"),
        APPEAL("appeal_id", "FROM appeals r JOIN claims x ON x.id = r.claim_id JOIN members m ON m.id = x.member_id");

        final String column;
        final String source;
        Kind(String column, String source) { this.column = column; this.source = source; }
    }
    enum Category { CLINICAL, BILLING, CORRESPONDENCE, OTHER }
    record Metadata(UUID id, UUID claimId, UUID authorizationId, UUID appealId, String category, String fileName,
        String mediaType, int sizeBytes, OffsetDateTime uploadedAt) {}
}
