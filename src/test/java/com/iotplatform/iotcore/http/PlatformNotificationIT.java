package com.iotplatform.iotcore.http;

import com.iotplatform.iotcore.IotCoreMain;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class PlatformNotificationIT extends OutboxRouterFixture {
    private static GenericContainer<?> rabbit;
    private static String notificationClasspath;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();

    @BeforeAll
    static void startBroker() throws IOException {
        notificationClasspath = Files.readString(requiredPath("platform.notification.classpathFile")).strip();
        assertFalse(notificationClasspath.isBlank());
        rabbit = new GenericContainer<>("rabbitmq:4.1")
                .withEnv("RABBITMQ_DEFAULT_USER", "platform_it")
                .withEnv("RABBITMQ_DEFAULT_PASS", "platform_it")
                .withExposedPorts(5672)
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*\n", 1));
        rabbit.start();
    }

    @AfterAll
    static void stopBroker() {
        if (rabbit != null) rabbit.close();
    }

    @Override
    protected String brokerUri() {
        return "amqp://platform_it:platform_it@" + rabbit.getHost() + ":" + rabbit.getMappedPort(5672);
    }

    @Test
    void sixBusinessEventsSurviveBrokerAndConsumerAbsence(@TempDir Path directory) throws Exception {
        int corePort = 8082;
        assertPortAvailable(corePort);
        assertPortAvailable(3001);
        String coreUrl = "http://127.0.0.1:" + corePort;
        var coreBuilder = process(directory, "core", System.getProperty("java.class.path"), IotCoreMain.class.getName());
        configureCoreProcess(coreBuilder);
        coreBuilder.environment().put("PORT", Integer.toString(corePort));
        byte[] recoveryKey = new byte[32];
        new java.security.SecureRandom().nextBytes(recoveryKey);
        coreBuilder.environment().put("PASSWORD_RESET_KEYS", "test:" + Base64.getEncoder().encodeToString(recoveryKey));
        coreBuilder.environment().put("PASSWORD_RESET_ACTIVE_KEY", "test");

        var telegramCalls = new AtomicInteger();
        var telegramFailures = new AtomicInteger();
        var failTelegram = new java.util.concurrent.atomic.AtomicBoolean();
        HttpServer telegram = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        telegram.createContext("/", exchange -> {
            try (exchange) {
                boolean send = exchange.getRequestURI().getPath().endsWith("/sendMessage");
                exchange.getRequestBody().readAllBytes();
                byte[] body = (send ? "{\"ok\":true,\"result\":{}}" : "{\"ok\":true,\"result\":[]}")
                        .getBytes(StandardCharsets.UTF_8);
                boolean fail = send && failTelegram.get();
                if (fail) telegramFailures.incrementAndGet();
                else if (send) telegramCalls.incrementAndGet();
                exchange.sendResponseHeaders(fail ? 429 : 200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        telegram.start();
        try (var smtp = new LocalSmtp(); var core = new Child(coreBuilder.start())) {
            awaitHttp(coreUrl, core.process());
            rabbitCommand("stop_app");
            List<UUID> ids;
            UUID device = UUID.randomUUID();
            String user;
            try {
                var registration = request(coreUrl, "POST", "/api/users", userBody(), 201);
                user = Json.MAPPER.readTree(registration).required("id").asText();
                db.update("INSERT INTO telegram_chats(user_id, chat_id) VALUES (?, ?)", UUID.fromString(user), 42L);
                request(coreUrl, "POST", "/api/devices", """
                        {"deviceId":"%s","userId":"%s","name":"Sensor","state":"ON","batteryLevel":60}
                        """.formatted(device, user), 202);
                request(coreUrl, "PUT", "/api/devices/" + device + "/limits",
                        "{\"batteryLimit\":20,\"telemetryLimits\":[]}", 200);
                request(coreUrl, "PUT", "/api/devices/" + device, """
                        {"deviceId":"%s","userId":"%s","name":"Sensor","state":"ON","batteryLevel":10}
                        """.formatted(device, user), 200);
                var rule = request(coreUrl, "POST", "/api/rules",
                        "{\"telemetryType\":1,\"operator\":\"LE\",\"value\":20,\"strict\":false}", 201);
                String ruleId = Json.MAPPER.readTree(rule).required("id").asText();
                request(coreUrl, "POST", "/api/devices/" + device + "/rules/" + ruleId, null, 204);
                request(coreUrl, "GET", "/api/devices/" + device + "/rules", null, 200);
                request(coreUrl, "POST", "/api/telemetry", telemetryBody(device), 202);
                request(coreUrl, "POST", "/api/notifications/devices/" + device + "/status", null, 202);
                request(coreUrl, "POST", "/api/password/request", "{\"email\":\"owner@example.test\"}", 202);
                assertEquals(List.of("user-registered", "device-registered", "battery-low", "telemetry-alert",
                                "device-status-requested", "password-reset-requested"),
                        db.query("SELECT event_type FROM notification_outbox ORDER BY id", row -> row.getString(1)));
                ids = db.query("SELECT event_id FROM notification_outbox ORDER BY id", row -> row.getObject(1, UUID.class));
            } finally {
                rabbitCommand("start_app");
            }
            await("Core publishes backlog with NS down", () -> outboxCount() == 0);
            assertEquals(0, smtp.messages.get());
            assertEquals(0, telegramCalls.get());

            String resetEnvelope = inspectBacklog(ids);
            var nsBuilder = process(directory, "notification", notificationClasspath, "com.iotplatform.notification.Main");
            nsBuilder.environment().putAll(java.util.Map.of(
                    "CORE_URL", coreUrl, "RABBITMQ_URI", brokerUri(), "NOTIFICATION_PORT", "0",
                    "NOTIFICATION_DATA_TOKEN", "test-token", "SMTP_HOST", "127.0.0.1",
                    "SMTP_PORT", Integer.toString(smtp.port()), "SMTP_FROM", "sender@example.test",
                    "SMTP_SECURITY", "NONE", "TELEGRAM_BOT_TOKEN", "test",
                    "TELEGRAM_API_URL", "http://127.0.0.1:" + telegram.getAddress().getPort()));
            try (var ns = new Child(nsBuilder.start())) {
                for (UUID id : ids) {
                    await("delivery committed for " + id, () -> count("""
                            SELECT count(*) FROM notification_event_delivery
                            WHERE event_id = ? AND outcome = 'DELIVERED'
                            """, id) > 0);
                }
                assertTrue(ns.process().isAlive());
                assertTrue(smtp.messages.get() >= 2, "registration and recovery must reach SMTP");
                assertTrue(telegramCalls.get() >= 1, "status must reach Telegram");
                String resetToken = smtp.mailMatch(java.util.regex.Pattern.compile("#reset=([a-zA-Z0-9_-]+)"));
                assertFalse(resetToken.isEmpty(), "Recovery email must contain an opaque token");
                assertFalse(resetEnvelope.contains(resetToken), "Recovery token must not enter AMQP");
                System.out.println("Six business events delivered after RabbitMQ and NS recovery");
                db.update("UPDATE users SET user_role = 'ADMIN' WHERE id = ?", UUID.fromString(user));
                verifyAdapterAndBrowser(directory, coreUrl, user, device, smtp);
                request(coreUrl, "PUT", "/api/users/" + user + "/notification-preferences",
                        "{\"emailIntervalSeconds\":0}", 200);
                verifyRetryAndReplay(coreUrl, device, smtp, telegramCalls, telegramFailures, failTelegram,
                        core, coreBuilder, ns, nsBuilder, directory);
            }
        } finally {
            telegram.stop(0);
        }
    }

    private String inspectBacklog(List<UUID> ids) throws Exception {
        var factory = new com.rabbitmq.client.ConnectionFactory();
        factory.setUri(brokerUri());
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            String resetEnvelope = null;
            for (UUID id : ids) {
                var delivery = channel.basicGet("notification.events", false);
                assertNotNull(delivery);
                assertEquals(id.toString(), delivery.getProps().getMessageId());
                assertEquals(2, delivery.getProps().getDeliveryMode());
                if (delivery.getEnvelope().getRoutingKey().equals("notification.password-reset-requested")) {
                    resetEnvelope = new String(delivery.getBody(), StandardCharsets.UTF_8);
                    var payload = Json.MAPPER.readTree(delivery.getBody()).required("payload");
                    assertEquals(1, payload.size());
                    UUID.fromString(payload.required("requestId").asText());
                }
            }
            assertNotNull(resetEnvelope);
            // Closing the test channel requeues the inspected, unacknowledged deliveries.
            return resetEnvelope;
        }
    }

    private void verifyRetryAndReplay(String coreUrl, UUID device, LocalSmtp smtp, AtomicInteger telegramCalls,
                                      AtomicInteger failures, java.util.concurrent.atomic.AtomicBoolean failTelegram,
                                      Child core, ProcessBuilder coreBuilder, Child ns, ProcessBuilder nsBuilder,
                                      Path directory) throws Exception {
        var factory = new com.rabbitmq.client.ConnectionFactory();
        factory.setUri(brokerUri());
        try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
            String audit = channel.queueDeclare().getQueue();
            channel.queueBind(audit, "iot.events", "notification.telemetry-alert");
            int initialMail = smtp.messages.get();
            int initialTelegram = telegramCalls.get();
            failTelegram.set(true);
            request(coreUrl, "POST", "/api/telemetry", Json.MAPPER.writeValueAsString(java.util.Map.of(
                    "deviceId", device, "time", java.time.Instant.now().toString(),
                    "telemetryType", 1, "value", 45)), 202);
            var event = awaitMessage(channel, audit, Duration.ofSeconds(20));
            UUID id = UUID.fromString(event.getProps().getMessageId());
            channel.basicAck(event.getEnvelope().getDeliveryTag(), false);
            await("email completes while Telegram fails", () -> smtp.messages.get() == initialMail + 1
                    && failures.get() >= 1 && delivered(id, "email"));
            ns.close();
            core.close();

            coreBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("core.log").toFile()));
            nsBuilder.redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("notification.log").toFile()));
            try (var restartedCore = new Child(coreBuilder.start())) {
                awaitHttp(coreUrl, restartedCore.process());
                try (var restartedNs = new Child(nsBuilder.start())) {
                    var dead = awaitMessage(channel, "notification.events.dlq", Duration.ofSeconds(200));
                    assertEquals(id.toString(), dead.getProps().getMessageId());
                    assertArrayEquals(event.getBody(), dead.getBody());
                    assertEquals(3, dead.getProps().getHeaders().get("x-notification-retry-count"));
                    assertTrue(failures.get() >= 4);
                    assertTrue(delivered(id, "email"));
                    assertFalse(delivered(id, "telegram"));
                    assertEquals(initialMail + 1, smtp.messages.get());

                    failTelegram.set(false);
                    channel.confirmSelect();
                    channel.basicPublish("iot.events", "notification.telemetry-alert", true,
                            dead.getProps(), dead.getBody());
                    channel.waitForConfirmsOrDie(5000);
                    await("Telegram completes after replay", () -> delivered(id, "telegram"));
                    channel.basicAck(dead.getEnvelope().getDeliveryTag(), false);
                    assertEquals(initialTelegram + 1, telegramCalls.get());
                    assertEquals(initialMail + 1, smtp.messages.get());
                    System.out.println("Retry: both processes restarted; three retries exhausted; original event replayed");
                    verifyRecoveryHandoffs(coreUrl, smtp, channel, directory);
                    assertTrue(restartedNs.process().isAlive());

                }
            }
        }
    }

    private void verifyRecoveryHandoffs(String coreUrl, LocalSmtp smtp, com.rabbitmq.client.Channel channel,
                                        Path directory) throws Exception {
        smtp.rejectBrowserMail.set(451);
        try {
            request(coreUrl, "POST", "/api/password/request", "{\"email\":\"browser@example.test\"}", 202);
            var retry = awaitMessage(channel, "notification.events.retry.5s", Duration.ofSeconds(15));
            String token = smtp.mailMatch(java.util.regex.Pattern.compile("#reset=([a-zA-Z0-9_-]+)"));
            assertFalse(token.isEmpty(), "SMTP fixture must receive the real test link");
            assertOpaqueRecovery(retry, token);
            smtp.rejectBrowserMail.set(550);
            channel.basicNack(retry.getEnvelope().getDeliveryTag(), false, true);
            var dead = awaitMessage(channel, "notification.events.dlq", Duration.ofSeconds(20));
            assertEquals(retry.getProps().getMessageId(), dead.getProps().getMessageId());
            assertArrayEquals(retry.getBody(), dead.getBody());
            assertOpaqueRecovery(dead, token);
            channel.basicAck(dead.getEnvelope().getDeliveryTag(), false);
            for (String log : List.of("core.log", "notification.log")) {
                assertFalse(Files.readString(directory.resolve(log)).contains(token), "Recovery token appears in " + log);
            }
            System.out.println("Recovery: actual reset token absent from retry, DLQ and application logs");
        } finally {
            smtp.rejectBrowserMail.set(0);
        }
    }

    private static void assertOpaqueRecovery(com.rabbitmq.client.GetResponse event, String token) throws IOException {
        var envelope = Json.MAPPER.readTree(event.getBody());
        assertEquals("password-reset-requested", envelope.required("type").asText());
        var payload = envelope.required("payload");
        assertEquals(1, payload.size());
        UUID.fromString(payload.required("requestId").asText());
        assertFalse(new String(event.getBody(), StandardCharsets.UTF_8).contains(token));
        assertFalse(event.getProps().getHeaders().toString().contains(token));
    }

    private boolean delivered(UUID id, String channel) {
        return count("""
                SELECT count(*) FROM notification_event_delivery
                WHERE event_id = ? AND channel = ? AND outcome = 'DELIVERED'
                """, id, channel) == 1;
    }

    private static com.rabbitmq.client.GetResponse awaitMessage(com.rabbitmq.client.Channel channel, String queue,
                                                                Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            var message = channel.basicGet(queue, false);
            if (message != null) return message;
            assertTrue(System.nanoTime() < deadline, () -> "No message in " + queue);
            Thread.sleep(200);
        }
    }

    private void verifyAdapterAndBrowser(Path directory, String coreUrl, String user, UUID device, LocalSmtp smtp)
            throws Exception {
        String adapterClasspath = Files.readString(requiredPath("platform.adapter.classpathFile")).strip();
        Path front = requiredPath("platform.front.directory").toRealPath();
        int adapterPort = freePort();
        String adapterUrl = "http://127.0.0.1:" + adapterPort;
        byte[] key = new byte[32];
        new java.security.SecureRandom().nextBytes(key);
        String encodedKey = Base64.getEncoder().encodeToString(key);
        var adapter = process(directory, "adapter", adapterClasspath, "org.example.HttpAdapter");
        adapter.environment().putAll(java.util.Map.of(
                "PORT", Integer.toString(adapterPort), "IOT_CORE_URL", coreUrl + "/api/telemetry",
                "IOT_AES_KEY", encodedKey));
        var simulator = process(directory, "simulator", adapterClasspath, "org.example.DeviceSimulator");
        simulator.environment().putAll(java.util.Map.of("ADAPTER_URL", adapterUrl, "IOT_AES_KEY", encodedKey));
        HttpServer frontend = HttpServer.create(new InetSocketAddress("127.0.0.1", 3001), 0);
        frontend.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                Path file = front.resolve(path.equals("/") ? "index.html" : path.substring(1)).normalize();
                if (!file.startsWith(front) || !Files.isRegularFile(file)) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                String contentType = switch (file.getFileName().toString()) {
                    case "index.html" -> "text/html; charset=UTF-8";
                    case "app.js" -> "text/javascript; charset=UTF-8";
                    case "style.css" -> "text/css; charset=UTF-8";
                    default -> "image/webp";
                };
                exchange.getResponseHeaders().set("Content-Type", contentType);
                exchange.sendResponseHeaders(200, Files.size(file));
                Files.copy(file, exchange.getResponseBody());
            }
        });
        frontend.start();
        try (var realAdapter = new Child(adapter.start())) {
            await("Adapter listener", () -> isListening(adapterPort, realAdapter.process()));
            try (var demo = new Child(simulator.start())) {
                assertTrue(demo.process().waitFor(20, TimeUnit.SECONDS), "DeviceSimulator did not finish");
                assertEquals(0, demo.process().exitValue());
            }
            try (var lines = Files.lines(directory.resolve("simulator.log"))) {
                var statuses = lines.filter(line -> line.stripLeading().startsWith("status")).toList();
                assertFalse(statuses.isEmpty());
                assertTrue(statuses.getFirst().endsWith("502"), statuses.toString());
                System.out.println("DeviceSimulator statuses: " + statuses);
            }
            String payload = Json.MAPPER.writeValueAsString(java.util.Map.of(
                    "deviceId", device, "time", java.time.Instant.now().toString(),
                    "telemetryType", 1, "value", 37.5));
            String envelope = adapterEnvelope(adapterClasspath, key, device, payload);
            request(adapterUrl, "POST", "/devices/" + device + "/telemetry", envelope, 202);

            int driverPort = freePort();
            var driverBuilder = new ProcessBuilder(requiredPath("platform.browser.driver").toString(),
                    "--port=" + driverPort, "--allowed-ips=127.0.0.1")
                    .directory(directory.toFile()).redirectErrorStream(true)
                    .redirectOutput(directory.resolve("webdriver.log").toFile());
            try (var driver = new Child(driverBuilder.start())) {
                await("ChromeDriver listener", () -> isListening(driverPort, driver.process()));
                try (var browser = new PlatformBrowser(http, driverPort, requiredPath("platform.browser.binary"))) {
                    browser.navigate("http://127.0.0.1:3001/");
                    browser.await("Login form", "return !document.querySelector('#screen-auth').hidden");
                    browser.fill("#auth-email", "owner@example.test");
                    browser.fill("#auth-password", "wrongPassword123");
                    browser.click("#auth-submit");
                    browser.await("Incorrect password shown", """
                            return document.querySelector('#auth-message').textContent.includes('Неверная почта или пароль')
                            """);
                    browser.fill("#auth-password", "password123");
                    browser.click("#auth-submit");
                    browser.await("Administrator logged in", "return !document.querySelector('#nav-users').hidden");
                    browser.await("Registered device in browser", """
                            return document.querySelector('.device-list-item')?.textContent.includes('Sensor')
                            """);
                    browser.click(".device-list-item");
                    browser.await("Adapter telemetry rendered in browser", """
                            return document.querySelector('#workspace-reading-cards').textContent.includes('37.5') ||
                                   document.querySelector('#workspace-reading-cards').textContent.includes('37,5')
                            """);
                    System.out.println("Frontend: administrator logged in; Adapter telemetry rendered in device workspace");
                    browser.click("#nav-users");
                    browser.await("User list error shown", """
                            return document.querySelector('#toast').classList.contains('show') &&
                                   document.querySelector('#toast').textContent.includes('Метод не поддерживается')
                            """);
                    assertEquals(0, browser.script("return document.querySelector('#users-list').children.length").asInt());
                    request(coreUrl, "GET", "/api/users?requesterId=" + user + "&limit=11&offset=0&search=owner",
                            null, 405);
                    browser.fill("#users-search-input", "owner");
                    browser.await("Search request with requesterId, limit, offset and search", """
                            return performance.getEntriesByType('resource').some(entry => {
                              const url = new URL(entry.name);
                              return url.pathname === '/api/users' &&
                                     url.searchParams.has('requesterId') &&
                                     url.searchParams.get('limit') === '11' &&
                                     url.searchParams.get('offset') === '0' &&
                                     url.searchParams.get('search') === 'owner';
                            });
                            """);
                    assertEquals(0, browser.script("return document.querySelector('#users-list').children.length").asInt());
                    System.out.println("Frontend admin: GET /api/users returned 405; error toast visible, list empty");
                    verifyBrowserActions(browser, coreUrl, user, smtp, directory);
                    verifyBrowserRegistration(browser, smtp);
                }
            }
        } finally {
            frontend.stop(0);
        }
    }

    private void verifyBrowserActions(PlatformBrowser browser, String coreUrl, String user,
                                      LocalSmtp smtp, Path directory) throws Exception {
        browser.click("button[data-view='devices']");
        browser.click("#add-device-btn");
        browser.fill("#dev-name", "Browser sensor");
        browser.fill("#dev-manufacturer", "Original manufacturer");
        browser.click("#add-form button[type='submit']");
        browser.await("Browser sensor created", """
                return [...document.querySelectorAll('.device-list-item')].some(e => e.textContent.includes('Browser sensor'))
                """);
        browser.script("""
                [...document.querySelectorAll('.device-list-item')].find(e => e.textContent.includes('Browser sensor')).click();
                """);
        String deviceId = browser.script("return document.querySelector('#workspace-id code').textContent").asText();
        browser.click("#workspace-actions button");
        browser.await("Device limits loaded", "return !document.querySelector('#settings-form').hidden");
        browser.click("#edit-manufacturer");
        browser.fill("#manufacturer-value", "Updated manufacturer");
        browser.click("#manufacturer-form button[type='submit']");
        browser.await("Manufacturer changed in details", """
                return !document.querySelector('#manufacturer-dialog').open &&
                       document.querySelector('#device-settings').textContent.includes('Updated manufacturer')
                """);
        browser.fill("#st-battery", "25");
        browser.click("#settings-form button[type='submit']");
        browser.await("Limits saved in UI", """
                return document.querySelector('#st-battery').value === '25' &&
                       document.querySelector('#toast').textContent.includes('Настройки сохранены')
                """);
        var limits = request(coreUrl, "GET", "/api/devices/" + deviceId + "/limits", null, 200);
        assertEquals(25, Json.MAPPER.readTree(limits).required("batteryLimit").asInt());
        browser.await("Limits dialog remains usable", "return !document.querySelector('#settings-form').hidden");
        browser.click("#dd-delete");
        browser.acceptAlert();
        browser.await("Browser sensor deleted", """
                return [...document.querySelectorAll('.device-list-item')].every(e => !e.textContent.includes('Browser sensor'))
                """);
        System.out.println("Frontend: device creation, manufacturer edit, limit save and deletion verified");
        browser.click("button[data-view='notifications']");
        browser.await("Notification preferences loaded", "return document.querySelector('#email-freq').options.length > 1");
        browser.script("""
                document.querySelector('#email-freq').value = '300';
                document.querySelector('#email-freq').dispatchEvent(new Event('change'));
                """);
        browser.click("#email-save");
        browser.await("Email preference saved", "return document.querySelector('#toast').textContent.includes('Email сохранены')");
        var prefs = request(coreUrl, "GET", "/api/users/" + user + "/notification-preferences", null, 200);
        assertEquals(300, Json.MAPPER.readTree(prefs).required("emailIntervalSeconds").asInt());

        System.out.println("Frontend: email preference saved and read back");
        String token = smtp.mailMatch(java.util.regex.Pattern.compile("#reset=([a-zA-Z0-9_-]+)"));
        assertFalse(token.isEmpty(), "The SMTP message must contain a recovery link");
        for (String log : List.of("core.log", "notification.log")) {
            assertFalse(Files.readString(directory.resolve(log)).contains(token), "Recovery token appears in " + log);
        }
        browser.navigate("about:blank");
        browser.navigate("http://127.0.0.1:3001/#reset=" + token);
        browser.await("Recovery dialog from email", "return document.querySelector('#password-dialog').open");
        browser.fill("#new-password", "changedPassword123");
        browser.fill("#repeat-password", "changedPassword123");
        browser.click("#password-form button[type='submit']");
        browser.await("Password changed", "return document.querySelector('#toast').textContent.includes('Пароль изменён')");
        browser.fill("#auth-email", "owner@example.test");
        browser.fill("#auth-password", "changedPassword123");
        browser.click("#auth-submit");
        browser.await("New password works", "return !document.querySelector('#screen-main').hidden");
        System.out.println("Frontend: password recovery link, password reset and login with new password verified");
    }

    private void verifyBrowserRegistration(PlatformBrowser browser, LocalSmtp smtp) throws Exception {
        browser.click("button[data-action='logout']");
        browser.await("Logged out", "return !document.querySelector('#screen-auth').hidden");
        browser.click("#register-btn");
        browser.fill("#auth-email", "browser@example.test");
        browser.fill("#auth-password", "browserPassword123");
        browser.fill("#auth-repeat", "browserPassword123");
        int mailBeforeRegistration = smtp.messages.get();
        browser.click("#auth-submit");
        browser.await("Registration confirmation view", "return !document.querySelector('#screen-confirm').hidden");
        String id = db.query("SELECT id FROM users WHERE email = ?", row -> row.getString(1),
                "browser@example.test").getFirst();
        await("Confirmation email reached SMTP", () -> smtp.messages.get() > mailBeforeRegistration);
        assertEquals(id, smtp.mailMatch(java.util.regex.Pattern.compile("(" + java.util.regex.Pattern.quote(id) + ")")));
        browser.fill("#confirm-id", id);
        browser.click("#confirm-submit");
        browser.await("Confirmation accepted in browser", """
                return !document.querySelector('#screen-auth').hidden &&
                       document.querySelector('#auth-message').textContent.includes('ID совпадает')
                """);
        System.out.println("Frontend: registration and email ID confirmation verified");
    }

    private static String adapterEnvelope(String classpath, byte[] key, UUID device, String payload) throws Exception {
        try (var adapter = classpathLoader(classpath)) {
            String timestamp = java.time.Instant.now().toString();
            long messageId = 1;
            var aadClass = adapter.loadClass("org.example.codec.Aad");
            var aad = (byte[]) aadClass.getMethod("build", String.class, String.class, long.class, String.class)
                    .invoke(null, "req", device.toString(), messageId, timestamp);
            var cipher = adapter.loadClass("org.example.crypto.AesGcmCipher");
            var ciphertext = (byte[]) cipher.getMethod("encrypt", byte[].class, byte[].class)
                    .invoke(cipher.getConstructor(byte[].class).newInstance(key), payload.getBytes(StandardCharsets.UTF_8), aad);
            var checksum = adapter.loadClass("org.example.codec.Checksum").getMethod("crc32Hex", byte[].class)
                    .invoke(null, ciphertext);
            return Json.MAPPER.writeValueAsString(java.util.Map.of(
                    "messageId", messageId, "timestamp", timestamp,
                    "payload", Base64.getEncoder().encodeToString(ciphertext), "checksum", checksum));
        }
    }

    private static java.net.URLClassLoader classpathLoader(String classpath) throws IOException {
        var entries = classpath.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator));
        var urls = new java.net.URL[entries.length];
        for (int i = 0; i < entries.length; i++) urls[i] = Path.of(entries[i]).toUri().toURL();
        return new java.net.URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
    }

    private static Path requiredPath(String property) {
        String value = System.getProperty(property);
        assertNotNull(value, "Set -D" + property + " to an absolute path");
        Path path = Path.of(value);
        assertTrue(path.isAbsolute() && Files.exists(path), property + " must exist");
        return path;
    }

    private static boolean isListening(int port, Process child) {
        assertTrue(child.isAlive(), () -> "Test process exited: " + child.exitValue());
        try (var socket = new java.net.Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 250);
            return true;
        } catch (IOException unavailable) {
            return false;
        }
    }

    private void rabbitCommand(String command) throws Exception {
        var result = rabbit.execInContainer("rabbitmqctl", command);
        assertEquals(0, result.getExitCode(), result.getStderr());
    }

    private String request(String url, String method, String path, String body, int expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(expected, response.statusCode(), method + " " + path);
        return response.body();
    }

    private void awaitHttp(String url, Process process) throws InterruptedException {
        await("Core HTTP listener", () -> {
            assertTrue(process.isAlive(), "Core exited");
            try {
                return http.send(HttpRequest.newBuilder(URI.create(url + "/api/notifications/settings"))
                                .timeout(Duration.ofSeconds(1)).GET().build(),
                        HttpResponse.BodyHandlers.discarding()).statusCode() == 200;
            } catch (IOException unavailable) {
                return false;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
    }

    private static void await(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, description);
            Thread.sleep(100);
        }
    }

    private static void assertPortAvailable(int port) throws IOException {
        try (var socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", port));
        }
    }

    private static int freePort() throws IOException {
        try (var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static ProcessBuilder process(Path directory, String name, String classpath, String main) {
        var builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, main).directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve(name + ".log").toFile());
        builder.environment().clear();
        return builder;
    }

    private record Child(Process process) implements AutoCloseable {
        @Override
        public void close() throws InterruptedException {
            process.destroy();
            try {
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    assertTrue(process.waitFor(5, TimeUnit.SECONDS));
                }
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }
    }

    private static final class LocalSmtp implements AutoCloseable {
        private final ServerSocket server = new ServerSocket();
        private final Thread worker;
        private final AtomicInteger messages = new AtomicInteger();
        private final AtomicInteger rejectBrowserMail = new AtomicInteger();
        private final java.util.concurrent.CopyOnWriteArrayList<byte[]> mail = new java.util.concurrent.CopyOnWriteArrayList<>();

        LocalSmtp() throws IOException {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            worker = Thread.ofVirtual().start(this::serve);
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve() {
            while (!server.isClosed()) {
                try (var socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    var output = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII));
                    reply(output, "220 localhost");
                    boolean browserRecipient = false;
                    for (String line; (line = input.readLine()) != null;) {
                        if (line.startsWith("RCPT TO:")) browserRecipient = line.contains("browser@example.test");
                        if (line.equals("DATA")) {
                            reply(output, "354 End with a dot");
                            var message = new StringBuilder();
                            while ((line = input.readLine()) != null && !line.equals(".")) {
                                message.append(line.startsWith("..") ? line.substring(1) : line).append("\r\n");
                            }
                            if (line == null) break;
                            mail.add(message.toString().getBytes(StandardCharsets.US_ASCII));
                            int status = browserRecipient ? rejectBrowserMail.get() : 0;
                            if (status != 0) {
                                reply(output, status + " Test delivery rejection");
                                continue;
                            }
                            messages.incrementAndGet();
                        }
                        if ("QUIT".equals(line)) {
                            reply(output, "221 Closing");
                            break;
                        }
                        reply(output, "250 OK");
                    }
                } catch (IOException failure) {
                    if (!server.isClosed()) throw new java.io.UncheckedIOException(failure);
                }
            }
        }

        String mailMatch(java.util.regex.Pattern pattern) throws Exception {
            try (var loader = classpathLoader(notificationClasspath)) {
                Thread current = Thread.currentThread();
                ClassLoader previous = current.getContextClassLoader();
                current.setContextClassLoader(loader);
                try {
                    var session = loader.loadClass("jakarta.mail.Session");
                    var config = session.getMethod("getInstance", java.util.Properties.class)
                            .invoke(null, new java.util.Properties());
                    var message = loader.loadClass("jakarta.mail.internet.MimeMessage")
                            .getConstructor(session, java.io.InputStream.class);
                    var part = loader.loadClass("jakarta.mail.Part");
                    var multipart = loader.loadClass("jakarta.mail.Multipart");
                    for (byte[] raw : mail.reversed()) {
                        var mime = message.newInstance(config, new java.io.ByteArrayInputStream(raw));
                        Object content = part.getMethod("getContent").invoke(mime);
                        if (multipart.isInstance(content)) {
                            Object plain = multipart.getMethod("getBodyPart", int.class).invoke(content, 0);
                            content = part.getMethod("getContent").invoke(plain);
                        }
                        if (content instanceof String text) {
                            var match = pattern.matcher(text);
                            if (match.find()) return match.group(1);
                        }
                    }
                    return "";
                } finally {
                    current.setContextClassLoader(previous);
                }
            }
        }

        private static void reply(PrintWriter output, String line) {
            output.print(line + "\r\n");
            output.flush();
        }

        @Override
        public void close() throws IOException, InterruptedException {
            server.close();
            worker.join(Duration.ofSeconds(6));
            assertFalse(worker.isAlive(), "SMTP fixture did not stop");
        }
    }
}
