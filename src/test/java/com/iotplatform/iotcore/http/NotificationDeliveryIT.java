package com.iotplatform.iotcore.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class NotificationDeliveryIT extends OutboxRouterFixture {
    private final String event = UUID.randomUUID().toString();
    private final String endpoint = "/internal/notifications/events/" + event + "/email/";

    @Test
    void concurrentClaimUsesOneTokenAndRejectsAnExpiredOwner() throws Exception {
        var start = new CountDownLatch(1);
        Callable<JsonNode> claimant = () -> {
            assertTrue(start.await(5, TimeUnit.SECONDS));
            return claim();
        };
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(claimant);
            var second = workers.submit(claimant);
            start.countDown();
            var replies = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertEquals(List.of("ACQUIRED", "BUSY"),
                    replies.stream().map(r -> r.required("state").asText()).sorted().toList());
            String old = replies.stream().filter(r -> r.has("claimToken")).findFirst().orElseThrow()
                    .required("claimToken").asText();
            assertEquals("BUSY", state(claim())); // first successful HTTP response may have been lost
            db.update("UPDATE notification_event_delivery SET lease_until=clock_timestamp()-interval '1 second'");
            assertEquals(409, post("complete", complete(old)).status());
            JsonNode replacement = claim();
            assertEquals("ACQUIRED", state(replacement));
            String token = replacement.required("claimToken").asText();
            assertNotEquals(old, token);
            assertEquals(409, post("release", tokenBody(old)).status());
            assertEquals(409, post("complete", complete(old)).status());
            assertEquals(204, post("release", tokenBody(token)).status());
            assertEquals(409, post("release", tokenBody(token)).status()); // response lost, safe replay
            String finalToken = claim().required("claimToken").asText();
            assertEquals(204, post("complete", complete(finalToken)).status());
            assertEquals(204, post("complete", complete(finalToken)).status());
            assertEquals("COMPLETED", state(claim()));
        }
    }

    @Test
    void bufferAndCompletionCommitTogetherAndReplayIsIdempotent() throws Exception {
        String owner = Json.MAPPER.readTree(call("POST", "/api/users", userBody()).body()).required("id").asText();
        String token = claim().required("claimToken").asText();
        String body = """
                {"claimToken":"%s","eventId":"%s","channel":"email","userId":"%s","type":"LOW_BATTERY",
                 "time":"2026-01-01T00:00:00Z","details":{},"telegramText":"test"}
                """.formatted(token, event, owner);
        assertEquals(400, post("buffer", body.replace("\"email\"","\"telegram\"")).status());
        assertEquals(409, post("buffer", body.replace(token, UUID.randomUUID().toString())).status());
        db.update("ALTER TABLE notification_buffer ADD CONSTRAINT test_reject CHECK (event_id IS NULL)");
        assertEquals(500, post("buffer", body).status());
        assertEquals(0, count("SELECT count(*) FROM notification_buffer"));
        assertEquals("BUSY", state(claim()));
        db.update("ALTER TABLE notification_buffer DROP CONSTRAINT test_reject");
        assertEquals(204, post("buffer", body).status());
        assertEquals(204, post("buffer", body).status()); // retry after a committed response was lost
        assertEquals(1, count("SELECT count(*) FROM notification_buffer WHERE event_id=?", UUID.fromString(event)));
        assertEquals("COMPLETED", state(claim()));
    }

    @Test
    void reappliesMigrationWithLegacyBufferRowsAndValidatesAuthorization() throws Exception {
        String owner = Json.MAPPER.readTree(call("POST", "/api/users", userBody()).body()).required("id").asText();
        db.update("DROP TABLE notification_event_delivery");
        db.update("ALTER TABLE notification_buffer DROP COLUMN event_id");
        db.update("""
                INSERT INTO notification_buffer(user_id,channel,type,event_time,details,telegram_text)
                VALUES (?, 'email', 'LOW_BATTERY', now(), '{}', 'legacy')
                """, UUID.fromString(owner));
        db.initSchema();
        db.initSchema();
        assertEquals(1, count("SELECT count(*) FROM notification_buffer WHERE event_id IS NULL AND telegram_text='legacy'"));
        assertEquals(401, router.handle("POST", endpoint + "claim", new byte[0], null).status());
        assertEquals(400, router.handle("POST", endpoint.replace(event, "1-1-1-1-1") + "claim",
                new byte[0], "Bearer test-token").status());
        assertEquals(400, router.handle("POST", endpoint.replace("email", "other") + "claim",
                new byte[0], "Bearer test-token").status());
        assertEquals(400, post("complete", "{}").status());
        assertEquals("ACQUIRED", state(claim()));
    }

    @Test
    void droppingEachHttpResponseDoesNotDuplicateWritesOrTransferOwnership() throws Exception {
        var drop = new AtomicReference<String>();
        var requestThatCommitted = new AtomicReference<ApiRouter.Response>();
        var http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/internal/notifications/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                var response = router.handle(exchange.getRequestMethod(), path, exchange.getRequestBody().readAllBytes(),
                        exchange.getRequestHeaders().getFirst("Authorization"));
                String operation = path.substring(path.lastIndexOf('/') + 1);
                String lost = drop.get();
                if (operation.equals(lost) && drop.compareAndSet(lost, null)) {
                    requestThatCommitted.set(response);
                    exchange.sendResponseHeaders(response.status() == 204 ? 200 : response.status(), 2);
                    return;
                }
                byte[] body = response.body();
                exchange.sendResponseHeaders(response.status(), body == null ? -1 : body.length);
                if (body != null) exchange.getResponseBody().write(body);
            }
        });
        http.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String base = "http://127.0.0.1:" + http.getAddress().getPort() + endpoint;
            drop.set("claim");
            assertThrows(IOException.class, () -> request(client, base, "claim", ""));
            String token = Json.MAPPER.readTree(requestThatCommitted.get().body()).required("claimToken").asText();
            assertEquals("BUSY", state(Json.MAPPER.readTree(request(client, base, "claim", "").body())));

            drop.set("release");
            assertThrows(IOException.class, () -> request(client, base, "release", tokenBody(token)));
            assertEquals(204, requestThatCommitted.get().status());
            assertEquals(409, request(client, base, "release", tokenBody(token)).statusCode());
            String next = Json.MAPPER.readTree(request(client, base, "claim", "").body()).required("claimToken").asText();
            assertNotEquals(token, next);
            assertEquals(409, request(client, base, "complete", complete(token)).statusCode());

            drop.set("complete");
            assertThrows(IOException.class, () -> request(client, base, "complete", complete(next)));
            assertEquals(204, requestThatCommitted.get().status());
            assertEquals(204, request(client, base, "complete", complete(next)).statusCode());
            assertEquals("COMPLETED", state(Json.MAPPER.readTree(request(client, base, "claim", "").body())));

            String owner = Json.MAPPER.readTree(call("POST", "/api/users", userBody()).body()).required("id").asText();
            String otherEvent = UUID.randomUUID().toString();
            String other = base.replace(event, otherEvent);
            String bufferToken = Json.MAPPER.readTree(request(client, other, "claim", "").body())
                    .required("claimToken").asText();
            String body = """
                    {"claimToken":"%s","eventId":"%s","channel":"email","userId":"%s","type":"LOW_BATTERY",
                     "time":"2026-01-01T00:00:00Z","details":{},"telegramText":"test"}
                    """.formatted(bufferToken, otherEvent, owner);
            drop.set("buffer");
            assertThrows(IOException.class, () -> request(client, other, "buffer", body));
            assertEquals(204, requestThatCommitted.get().status());
            assertEquals(204, request(client, other, "buffer", body).statusCode());
            assertEquals(1, count("SELECT count(*) FROM notification_buffer WHERE event_id=?",
                    UUID.fromString(otherEvent)));
            assertEquals("COMPLETED", state(Json.MAPPER.readTree(request(client, other, "claim", "").body())));
        } finally {
            http.stop(0);
        }
    }

    private static HttpResponse<String> request(HttpClient client, String base, String action, String body)
            throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(base + action))
                .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer test-token")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void duplicateDeliveryKeepsCompletedChannelWhileOtherLeaseExpires() throws Exception {
        String emailToken = claim().required("claimToken").asText();
        assertEquals(204, post("complete", complete(emailToken)).status());

        String telegramToken = claim("telegram").required("claimToken").asText();
        assertEquals("COMPLETED", state(claim()));
        assertEquals("BUSY", state(claim("telegram")));
        assertEquals(1, db.update("""
                UPDATE notification_event_delivery
                SET lease_until=clock_timestamp()-interval '1 second'
                WHERE event_id=? AND channel='telegram'
                """, UUID.fromString(event)));

        var reclaimed = claim("telegram");
        assertEquals("ACQUIRED", state(reclaimed));
        String next = reclaimed.required("claimToken").asText();
        assertNotEquals(telegramToken, next);
        assertEquals(409, post("telegram", "complete", complete(telegramToken)).status());
        assertEquals("COMPLETED", state(claim()));
        assertEquals(204, post("telegram", "complete", complete(next)).status());

        for (String channel : List.of("email", "telegram")) {
            assertEquals("COMPLETED", state(claim(channel)));
        }
        assertEquals(2, count("""
                SELECT count(*) FROM notification_event_delivery
                WHERE event_id=? AND status='COMPLETED'
                """, UUID.fromString(event)));
    }

    private JsonNode claim() throws Exception {
        return claim("email");
    }

    private JsonNode claim(String channel) throws Exception {
        var reply = post(channel, "claim", "");
        assertEquals(200, reply.status());
        return Json.MAPPER.readTree(reply.body());
    }

    private static String state(JsonNode reply) {
        return reply.required("state").asText();
    }

    private ApiRouter.Response post(String operation, String body) {
        return post("email", operation, body);
    }

    private ApiRouter.Response post(String channel, String operation, String body) {
        String path = endpoint.replace("/email/", "/" + channel + "/") + operation;
        return router.handle("POST", path, body.getBytes(UTF_8), "Bearer test-token");
    }

    private static String complete(String token) {
        return "{\"claimToken\":\"" + token + "\",\"outcome\":\"DELIVERED\"}";
    }

    private static String tokenBody(String token) {
        return "{\"claimToken\":\"" + token + "\"}";
    }
}
