package com.careclaim.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class AuthService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwt;
    private final String dummyHash;

    AuthService(JdbcClient db, PasswordEncoder passwords, JwtEncoder jwt) {
        this.db = db;
        this.passwords = passwords;
        this.jwt = jwt;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    Login login(String email, String password) {
        String normalized = email.strip().toLowerCase(Locale.ROOT);
        int attempts = db.sql("""
                INSERT INTO login_throttles (account_key, window_start, attempts)
                VALUES (:key, CURRENT_TIMESTAMP, 1)
                ON CONFLICT (account_key) DO UPDATE SET
                  attempts = CASE WHEN login_throttles.window_start < CURRENT_TIMESTAMP - INTERVAL '5 minutes'
                    THEN 1 ELSE LEAST(login_throttles.attempts + 1, 100) END,
                  window_start = CASE WHEN login_throttles.window_start < CURRENT_TIMESTAMP - INTERVAL '5 minutes'
                    THEN CURRENT_TIMESTAMP ELSE login_throttles.window_start END
                RETURNING attempts
                """).param("key", digest(normalized)).query(Integer.class).single();
        if (attempts > 10) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Try again in a few minutes.");
        }
        var user = db.sql("""
                SELECT id, email, display_name, password_hash, active, token_version
                FROM users WHERE email = :email
                """).param("email", normalized).query(Account.class).optional();
        boolean matches = password.getBytes(StandardCharsets.UTF_8).length <= 72 && passwords.matches(password, user.map(Account::passwordHash).orElse(dummyHash));
        if (!matches || user.isEmpty() || !user.get().active()) {
            throw unauthorized();
        }
        db.sql("DELETE FROM login_throttles WHERE account_key = :key")
            .param("key", digest(normalized)).update();
        return issue(user.get());
    }

    @Transactional
    Login refresh(String token) {
        if (token == null) {
            throw unauthorized();
        }
        UUID userId = db.sql("""
                UPDATE refresh_sessions SET revoked_at = CURRENT_TIMESTAMP
                WHERE token_hash = :hash AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP
                RETURNING user_id
                """).param("hash", digest(token)).query(UUID.class).optional().orElseThrow(AuthService::unauthorized);
        Account user = db.sql("""
                SELECT id, email, display_name, password_hash, active, token_version
                FROM users WHERE id = :id AND active
                """).param("id", userId).query(Account.class).optional().orElseThrow(AuthService::unauthorized);
        return issue(user);
    }

    @Transactional
    void logout(String token) {
        if (token == null) {
            return;
        }
        db.sql("""
            UPDATE refresh_sessions SET revoked_at = CURRENT_TIMESTAMP
            WHERE token_hash = :hash AND revoked_at IS NULL
            """).param("hash", digest(token)).update();
    }

    private Login issue(Account user) {
        List<String> roles = db.sql("SELECT role_name FROM user_roles WHERE user_id = :id ORDER BY role_name")
            .param("id", user.id()).query(String.class).list();
        Instant now = Instant.now();
        UUID sessionId = UUID.randomUUID();
        var claims = JwtClaimsSet.builder().issuer("careclaim").subject(user.id().toString())
            .issuedAt(now).expiresAt(now.plus(5, ChronoUnit.MINUTES))
            .claim("roles", roles).claim("ver", user.tokenVersion()).claim("sid", sessionId.toString()).build();
        var access = jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims));
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        db.sql("INSERT INTO refresh_sessions (token_hash, user_id, expires_at, session_id) VALUES (:hash, :id, :expires, :session)")
            .param("hash", digest(refresh)).param("id", user.id()).param("session", sessionId)
            .param("expires", OffsetDateTime.ofInstant(now.plus(7, ChronoUnit.DAYS), ZoneOffset.UTC)).update();
        return new Login(new Session(access.getTokenValue(), user.displayName(), roles), refresh);
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable.", exception);
        }
    }

    private static ResponseStatusException unauthorized() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Sign-in is required.");
    }

    record Account(UUID id, String email, String displayName, String passwordHash, boolean active, int tokenVersion) {}
    record Session(String accessToken, String displayName, List<String> roles) {}
    record Login(Session session, String refreshToken) {}
}
