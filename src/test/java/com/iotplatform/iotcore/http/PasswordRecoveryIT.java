package com.iotplatform.iotcore.http;

import com.iotplatform.iotcore.exception.DatabaseException;
import com.iotplatform.iotcore.service.PasswordRecovery;
import com.iotplatform.iotcore.service.PasswordRecoveryKeys;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class PasswordRecoveryIT extends OutboxRouterFixture {
    private static final String EMAIL = "owner@example.test";
    private static final String FRONTEND = "https://iot.example.test/";
    private static final String LINK_PREFIX = FRONTEND + "#reset=";

    @Test
    void onlyOpaqueRequestIdReachesOutboxAndOnlyCurrentTokenCanBeUsed() throws Exception {
        registerUser();
        var recovery = recovery();
        recovery.request("missing@example.test");
        recovery.request(" OWNER@example.test ");
        recovery.request(EMAIL);
        assertEquals(1, recoveryEventCount());

        UUID first = requestId();
        var delivery = recovery.lookup(first).orElseThrow();
        assertEquals(EMAIL, delivery.email());
        assertEquals(db.query("SELECT password_reset_expires FROM users WHERE password_reset_request_id = ?",
                row -> row.getObject(1, OffsetDateTime.class).toInstant(), first).getFirst(), delivery.expiresAt());
        assertTrue(delivery.resetLink().startsWith(LINK_PREFIX));
        String firstToken = delivery.resetLink().substring(LINK_PREFIX.length());

        db.update("UPDATE users SET password_reset_sent = now() - interval '2 minutes'");
        recovery.request(EMAIL);
        UUID second = requestId();
        assertNotEquals(first, second);
        assertTrue(recovery.lookup(first).isEmpty());
        assertFalse(recovery.reset(firstToken, "new-password"));
        String secondToken = recovery.lookup(second).orElseThrow().resetLink().substring(LINK_PREFIX.length());

        assertTrue(recovery.reset(secondToken, "new-password"));
        assertFalse(recovery.reset(secondToken, "new-password"));
        assertTrue(recovery.lookup(second).isEmpty());
        assertEquals(0, storedRecoveryMaterial());
    }

    @Test
    void rollsBackRecoveryWhenOutboxInsertFails() {
        registerUser();
        db.update("ALTER TABLE notification_outbox ADD CHECK (event_type <> 'password-reset-requested')");
        assertThrows(DatabaseException.class, () -> recovery().request(EMAIL));
        assertEquals(0, recoveryEventCount());
        assertEquals(0, storedRecoveryMaterial());
        assertEquals(0, count("SELECT count(*) FROM users WHERE password_reset_sent IS NOT NULL"));
    }

    @Test
    void protectedLookupAndErasePreservePublicResetContract() throws Exception {
        registerUser();
        assertEquals(400, call("POST", "/api/password/request", """
                {"email":"invalid"}
                """).status());
        assertEquals(202, call("POST", "/api/password/request", """
                {"email":"missing@example.test"}
                """).status());
        assertEquals(0, recoveryEventCount());
        assertEquals(202, call("POST", "/api/password/request", """
                {"email":"owner@example.test"}
                """).status());

        UUID id = requestId();
        String path = "/internal/notifications/password-recoveries/" + id;
        String auth = "Bearer test-token";
        assertEquals(401, router.handle("GET", path, null, null).status());
        assertEquals(401, router.handle("DELETE", path, null, "Bearer wrong").status());
        assertEquals(204, router.handle("DELETE", "/internal/notifications/password-recoveries/"
                + UUID.randomUUID(), null, auth).status());

        var channel = new EmbeddedChannel(new ApiHandler(router));
        try {
            var encoded = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                    path.replace("password-recoveries", "%70assword-recoveries"));
            encoded.headers().set(HttpHeaderNames.AUTHORIZATION, auth);
            channel.writeInbound(encoded);
            FullHttpResponse protectedReply = channel.readOutbound();
            try {
                assertEquals(200, protectedReply.status().code());
                assertEquals("no-store", protectedReply.headers().get(HttpHeaderNames.CACHE_CONTROL));
            } finally {
                protectedReply.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }

        var response = router.handle("GET", path, null, auth);
        assertEquals(200, response.status());
        var material = Json.MAPPER.readTree(response.body());
        assertEquals(EMAIL, material.path("email").asText());
        assertEquals(db.query("SELECT password_reset_expires FROM users WHERE password_reset_request_id = ?",
                row -> row.getObject(1, OffsetDateTime.class).toInstant(), id).getFirst(),
                Instant.parse(material.path("expiresAt").asText()));
        String link = material.path("resetLink").asText();
        String prefix = "http://127.0.0.1:3001/#reset=";
        assertTrue(link.startsWith(prefix));
        String token = link.substring(prefix.length());

        assertEquals(204, router.handle("DELETE", path, null, auth).status());
        assertEquals(204, router.handle("DELETE", path, null, auth).status());
        assertEquals(404, router.handle("GET", path, null, auth).status());
        assertEquals(0, count("SELECT count(*) FROM users WHERE password_reset_nonce IS NOT NULL "
                + "OR password_reset_ciphertext IS NOT NULL OR password_reset_key_version IS NOT NULL"));
        String reset = """
                {"token":"%s","password":"new-password"}
                """.formatted(token);
        assertEquals(204, call("POST", "/api/password/reset", reset).status());
        assertEquals(400, call("POST", "/api/password/reset", reset).status());
        assertEquals(0, storedRecoveryMaterial());
    }

    @Override
    protected PasswordRecoveryKeys recoveryKeys() {
        return PasswordRecoveryKeys.fromEnvironment(Map.of(
                "PASSWORD_RESET_ACTIVE_KEY", "router-test",
                "PASSWORD_RESET_KEYS", keyEntry("router-test")
        ));
    }

    @Test
    void passwordChangeAndExpiryClearRecoveryMaterial() throws Exception {
        UUID id = registerUser();
        var recovery = recovery();
        recovery.request(EMAIL);
        UUID first = requestId();
        assertTrue(recovery.change(id, "password123", "new-password"));
        assertTrue(recovery.lookup(first).isEmpty());
        assertEquals(0, storedRecoveryMaterial());

        db.update("UPDATE users SET password_reset_sent = now() - interval '2 minutes'");
        recovery.request(EMAIL);
        UUID second = requestId();
        db.update("UPDATE users SET password_reset_expires = now() - interval '1 second'");
        assertTrue(recovery.lookup(second).isEmpty());
        assertEquals(1, recovery.purgeExpired());
        assertEquals(0, storedRecoveryMaterial());
        assertEquals(0, recovery.purgeExpired());
    }

    @Test
    void rejectsCorruptedEncryptedMaterialAndDoesNotIssueWithoutKey() throws Exception {
        registerUser();
        var disabled = new PasswordRecovery(db, outbox::enqueue, PasswordRecoveryKeys.fromEnvironment(Map.of()),
                FRONTEND);
        disabled.request(EMAIL);
        assertEquals(0, recoveryEventCount());
        assertEquals(0, storedRecoveryMaterial());

        var recovery = recovery();
        recovery.request(EMAIL);
        UUID id = requestId();
        db.update("UPDATE users SET password_reset_ciphertext = set_byte(password_reset_ciphertext, 0, "
                + "get_byte(password_reset_ciphertext, 0) # 1)");
        assertThrows(IllegalStateException.class, () -> recovery.lookup(id));
    }

    @Test
    void preservesExistingResetAndReadsOlderKeysAfterRotation() throws Exception {
        UUID user = registerUser();
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String legacyToken = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.update("""
                UPDATE users SET password_reset_hash = ?,
                    password_reset_expires = now() + interval '20 minutes'
                WHERE id = ?
                """, MessageDigest.getInstance("SHA-256").digest(legacyToken.getBytes(StandardCharsets.US_ASCII)),
                user);
        db.initSchema();

        var disabled = new PasswordRecovery(db, outbox::enqueue, PasswordRecoveryKeys.fromEnvironment(Map.of()),
                FRONTEND);
        assertTrue(disabled.reset(legacyToken, "updated-password"));

        String firstEntry = keyEntry("first");
        PasswordRecovery beforeRotation = recovery("first", firstEntry);
        beforeRotation.request(EMAIL);
        UUID request = requestId();

        PasswordRecovery afterRotation = recovery("second", firstEntry + "," + keyEntry("second"));
        assertEquals(beforeRotation.lookup(request), afterRotation.lookup(request));
        assertTrue(afterRotation.lookup(request).isPresent());
    }

    private UUID registerUser() {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        return db.query("SELECT id FROM users WHERE email = ?", row -> row.getObject(1, UUID.class), EMAIL)
                .getFirst();
    }

    private PasswordRecovery recovery() {
        return recovery("test-v1", keyEntry("test-v1"));
    }

    private PasswordRecovery recovery(String version, String entries) {
        return new PasswordRecovery(db, outbox::enqueue, PasswordRecoveryKeys.fromEnvironment(Map.of(
                "PASSWORD_RESET_ACTIVE_KEY", version,
                "PASSWORD_RESET_KEYS", entries
        )), FRONTEND);
    }

    private static String keyEntry(String version) {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return version + ":" + Base64.getEncoder().encodeToString(key);
    }

    private UUID requestId() throws Exception {
        String payload = db.query("""
                SELECT envelope->'payload' FROM notification_outbox
                WHERE event_type = 'password-reset-requested' ORDER BY id DESC LIMIT 1
                """, row -> row.getString(1)).getFirst();
        var json = Json.MAPPER.readTree(payload);
        assertEquals(1, json.size());
        assertTrue(json.path("requestId").isTextual());
        return UUID.fromString(json.path("requestId").asText());
    }

    private long recoveryEventCount() {
        return count("SELECT count(*) FROM notification_outbox WHERE event_type = 'password-reset-requested'");
    }

    private long storedRecoveryMaterial() {
        return count("""
                SELECT count(*) FROM users WHERE password_reset_hash IS NOT NULL
                    OR password_reset_expires IS NOT NULL OR password_reset_request_id IS NOT NULL
                    OR password_reset_key_version IS NOT NULL OR password_reset_nonce IS NOT NULL
                    OR password_reset_ciphertext IS NOT NULL
                """);
    }
}
