package com.iotplatform.iotcore.service;

import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.exception.ValidationException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;

public final class PasswordRecovery {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int PURGE_BATCH_SIZE = 128;
    private static final String CLEAR_ENCRYPTED =
            "password_reset_key_version = NULL, password_reset_nonce = NULL, password_reset_ciphertext = NULL, password_reset_delivery_code = NULL";
    private static final String CLEAR_REQUEST = "password_reset_hash = NULL, password_reset_expires = NULL, "
            + "password_reset_request_id = NULL, " + CLEAR_ENCRYPTED;

    private final DatabaseUtils database;
    private final BiConsumer<String, Object> enqueue;
    
    private final String frontendBaseUrl;

    public PasswordRecovery(DatabaseUtils database, BiConsumer<String, Object> enqueue, PasswordRecoveryKeys keys,
                            String frontendBaseUrl) {
        this.database = database;
        this.enqueue = enqueue;

        this.frontendBaseUrl = frontendBaseUrl;
        URI frontend;
        try {
            frontend = URI.create(frontendBaseUrl);
        } catch (IllegalArgumentException invalidUri) {
            throw new IllegalStateException("Некорректный IOT_FRONTEND_URL");
        }
        if (frontend.getHost() == null || frontend.getFragment() != null
                || !("http".equals(frontend.getScheme()) || "https".equals(frontend.getScheme()))) {
            throw new IllegalStateException("Некорректный IOT_FRONTEND_URL");
        }
    }

    public void request(String email) {
        if (email == null || email.length() > 254 || !email.strip().matches("[^\\s@]+@[^\\s@]+")) {
            throw new ValidationException(Map.of("email", "Введите корректную почту"));
        }


        String address = email.strip().toLowerCase(Locale.ROOT);
        UUID requestId = UUID.randomUUID();
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);


        database.transaction(() -> {
            int changed = database.update("""
                    UPDATE users SET password_reset_hash = ?,
                        password_reset_expires = TIMESTAMPTZ '9999-12-31 00:00:00+00',
                        password_reset_sent = now(), password_reset_request_id = ?,
                        password_reset_key_version = NULL, password_reset_nonce = NULL, password_reset_ciphertext = NULL, password_reset_delivery_code = ?
                    WHERE id = (SELECT id FROM users WHERE email = ? AND is_confirmed ORDER BY id LIMIT 1)
                        AND (password_reset_sent IS NULL
                        OR password_reset_sent <= now() - interval '1 minute')
                    """, digest(token), requestId, token,
                    address);
            if (changed > 0) enqueue.accept("password-reset-requested", Map.of("requestId", requestId));
            return null;
        });
    }

    public Optional<Delivery> lookup(UUID requestId) {
        return database.query("""
                SELECT email, password_reset_delivery_code, password_reset_expires
                FROM users WHERE password_reset_request_id = ? AND password_reset_hash IS NOT NULL
                    AND password_reset_expires > now() AND password_reset_delivery_code IS NOT NULL
                """, row -> {
            String token = row.getString(2);
            return new Delivery(row.getString(1), token,
                    row.getObject(3, OffsetDateTime.class).toInstant());
        }, requestId).stream().findFirst();
    }

    public void eraseMaterial(UUID requestId) {
        database.update("UPDATE users SET " + CLEAR_ENCRYPTED
                + " WHERE password_reset_request_id = ? AND password_reset_delivery_code IS NOT NULL", requestId);
    }

    public int purgeExpired() {
        return database.update("""
                WITH expired AS (
                    SELECT id FROM users WHERE password_reset_expires <= now()
                    ORDER BY password_reset_expires, id LIMIT ? FOR UPDATE SKIP LOCKED
                )
                UPDATE users SET %s FROM expired WHERE users.id = expired.id
                """.formatted(CLEAR_REQUEST), PURGE_BATCH_SIZE);
    }

    public boolean reset(String token, String password) {
        validatePassword(password);
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) return false;
        byte[] hash = digest(token);
        if (database.query("SELECT 1 FROM users WHERE password_reset_hash = ? AND password_reset_expires > now()",
                row -> 1, hash).isEmpty()) return false;
        return database.update("UPDATE users SET password_hash = ?, " + CLEAR_REQUEST
                + " WHERE password_reset_hash = ? AND password_reset_expires > now()",
                PasswordHasher.hash(password), hash) > 0;
    }

    /** Promote the emailed password only when its recipient uses it to sign in. */
    public boolean activatePassword(String email, String password) {
        if (email == null || password == null || !password.matches("[A-Za-z0-9_-]{43}")) return false;
        String address = email.strip().toLowerCase(Locale.ROOT);
        byte[] hash = digest(password);
        if (database.query("SELECT 1 FROM users WHERE email = ? AND is_confirmed AND password_reset_hash = ? AND password_reset_expires > now()",
                row -> 1, address, hash).isEmpty()) return false;
        return database.update("UPDATE users SET password_hash = ?, " + CLEAR_REQUEST
                + " WHERE email = ? AND is_confirmed AND password_reset_hash = ? AND password_reset_expires > now()",
                PasswordHasher.hash(password), address, hash) > 0;
    }

    public boolean change(UUID id, String currentPassword, String password) {
        validatePassword(password);
        if (currentPassword == null || currentPassword.length() > 256) return false;
        var hashes = database.query("SELECT password_hash FROM users WHERE id = ?", row -> row.getBytes(1), id);
        if (hashes.isEmpty() || !PasswordHasher.matches(currentPassword, hashes.getFirst())) return false;
        return database.update("UPDATE users SET password_hash = ?, " + CLEAR_REQUEST
                + " WHERE id = ? AND password_hash = ?", PasswordHasher.hash(password), id, hashes.getFirst()) > 0;
    }

    private static void validatePassword(String password) {
        if (password == null || password.length() < 8 || password.length() > 256) {
            throw new ValidationException(Map.of("password", "Пароль должен содержать от 8 до 256 символов"));
        }
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public record Delivery(String email, String resetLink, Instant expiresAt) {
        @Override
        public String toString() {
            return "Delivery[redacted]";
        }
    }
}
