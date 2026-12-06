package com.iotplatform.iotcore.http;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class NotificationSettingsIT extends OutboxRouterFixture {
    private static final String PUBLIC = "/api/notifications/settings";
    private static final String INTERNAL = "/internal/notifications/settings";

    @Test
    void publicSettingsReadAndUpdateWithoutNotificationService() throws Exception {
        assertSettings(call("GET", PUBLIC, ""), 25.0, 5.0);
        assertSettings(call("PUT", PUBLIC, "{\"norm\":-12.5,\"deviation\":null}"), -12.5, 5.0);
        assertSettings(call("PUT", PUBLIC, "{\"deviation\":0}"), -12.5, 0.0);
        assertSettings(call("GET", PUBLIC, ""), -12.5, 0.0);
        assertEquals(0, outboxCount());
    }

    @Test
    void invalidSettingsReturnFieldErrorsWithoutChanges() throws Exception {
        var empty = call("PUT", PUBLIC, "{}");
        assertEquals(400, empty.status());
        assertEquals("укажите norm и/или deviation", Json.MAPPER.readTree(empty.body()).path("body").asText());

        var rejected = call("PUT", PUBLIC, "{\"norm\":1e999,\"deviation\":-1}");
        assertEquals(400, rejected.status());
        var errors = Json.MAPPER.readTree(rejected.body());
        assertEquals("должно быть числом", errors.path("norm").asText());
        assertEquals("должно быть числом не меньше 0", errors.path("deviation").asText());
        assertSettings(call("GET", PUBLIC, ""), 25.0, 5.0);
    }

    @Test
    void concurrentPublicAndPrivateUpdatesPreserveBothFields() throws Exception {
        var start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var norm = workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return call("PUT", PUBLIC, "{\"norm\":37.5}");
            });
            var deviation = workers.submit(() -> {
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return internal("PUT", "{\"deviation\":8.5}", "Bearer test-token");
            });
            start.countDown();
            assertEquals(200, norm.get(10, TimeUnit.SECONDS).status());
            assertEquals(204, deviation.get(10, TimeUnit.SECONDS).status());
        }

        assertSettings(call("GET", PUBLIC, ""), 37.5, 8.5);
        assertSettings(internal("GET", "", "Bearer test-token"), 37.5, 8.5);
        assertEquals(401, internal("PUT", "{\"norm\":10}", null).status());
        assertSettings(call("GET", PUBLIC, ""), 37.5, 8.5);
    }

    @Test
    void privatePutCanReturnTheSavedSnapshotAndRetainsLegacy204() throws Exception {
        String auth = "Bearer test-token";
        var saved = router.handle("PUT", INTERNAL + "?return=representation",
                "{\"deviation\":8.5}".getBytes(StandardCharsets.UTF_8), auth);
        assertEquals(204, internal("PUT", "{\"norm\":37.5}", auth).status());
        assertSettings(saved, 25.0, 8.5);
        assertSettings(internal("GET", "", auth), 37.5, 8.5);
    }

    private ApiRouter.Response internal(String method, String body, String auth) {
        return router.handle(method, INTERNAL, body.getBytes(StandardCharsets.UTF_8), auth);
    }

    private static void assertSettings(ApiRouter.Response response, double norm, double deviation)
            throws Exception {
        assertEquals(200, response.status());
        var json = Json.MAPPER.readTree(response.body());
        assertEquals(2, json.size());
        assertTrue(json.required("norm").isNumber());
        assertTrue(json.required("deviation").isNumber());
        assertEquals(norm, json.required("norm").asDouble());
        assertEquals(deviation, json.required("deviation").asDouble());
    }
}
