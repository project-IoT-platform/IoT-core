package com.iotplatform.iotcore.http;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.iotplatform.iotcore.IotCoreMain;
import com.iotplatform.iotcore.broker.NotificationOutbox;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.GetResponse;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

class OutboxPublishIT extends OutboxRouterFixture {
    private static final String EXCHANGE = "iot.events";
    private static final String QUEUE = "notification.events";
    private static GenericContainer<?> rabbit;

    @BeforeAll
    static void startRabbit() {
        rabbit = new GenericContainer<>("rabbitmq:4.1")
                .withEnv("RABBITMQ_DEFAULT_USER", "outbox_it")
                .withEnv("RABBITMQ_DEFAULT_PASS", "outbox_it")
                .withExposedPorts(5672)
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*\\n", 1));
        rabbit.start();
    }

    @AfterAll
    static void stopRabbit() {
        if (rabbit != null) rabbit.close();
    }

    @Override
    protected String brokerUri() {
        return "amqp://outbox_it:outbox_it@" + rabbit.getHost() + ":" + rabbit.getMappedPort(5672);
    }

    @AfterEach
    void closePublisher() throws Exception {
        if (outbox != null) outbox.close();
    }

    @Test
    void pub01PublishesAllFourV1Events() throws Exception {
        var user = call("POST", "/api/users", userBody());
        assertEquals(201, user.status());
        String userId = Json.MAPPER.readTree(user.body()).required("id").asText();
        UUID registered = UUID.randomUUID();
        assertEquals(202, call("POST", "/api/devices", """
                {"deviceId":"%s","userId":"%s","name":"Sensor","state":"ON","batteryLevel":60}
                """.formatted(registered, userId)).status());

        UUID monitored = seedDevice();
        assertEquals(200, updateBattery(monitored, 10));
        seedNonStrictRule(monitored);
        assertEquals(202, call("POST", "/api/telemetry", telemetryBody(monitored)).status());
        assertEquals(4, outboxCount());
        var ids = db.query("SELECT event_id FROM notification_outbox ORDER BY id",
                row -> row.getObject(1, UUID.class));

        drain();
        assertEquals(0, outboxCount());
        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            JsonNode registration = received(channel, "user-registered", ids.get(0),
                    Set.of("userId", "username", "email"));
            assertEquals(userId, registration.required("userId").asText());
            assertEquals("owner", registration.required("username").asText());
            assertEquals("owner@example.test", registration.required("email").asText());
            JsonNode device = received(channel, "device-registered", ids.get(1),
                    Set.of("deviceId", "userId", "name", "manufacturer", "batteryLevel",
                            "state", "geolocation", "lastDataTime"));
            assertEquals(registered.toString(), device.required("deviceId").asText());
            assertEquals(userId, device.required("userId").asText());
            assertEquals("Sensor", device.required("name").asText());
            assertEquals("ON", device.required("state").asText());
            assertEquals(60, device.required("batteryLevel").intValue());
            JsonNode battery = received(channel, "battery-low", ids.get(2),
                    Set.of("deviceId", "batteryLevel", "belowBy", "lowerBound"));
            assertEquals(monitored.toString(), battery.required("deviceId").asText());
            assertEquals(10, battery.required("batteryLevel").intValue());
            assertEquals(10, battery.required("belowBy").intValue());
            assertEquals(20, battery.required("lowerBound").intValue());
            JsonNode telemetry = received(channel, "telemetry-alert", ids.get(3),
                    Set.of("deviceId", "time", "telemetryType", "value", "deviation", "lowerBound", "upperBound"));
            assertEquals(monitored.toString(), telemetry.required("deviceId").asText());
            assertEquals("2026-11-26T00:00:00Z", telemetry.required("time").asText());
            assertEquals(1, telemetry.required("telemetryType").intValue());
            assertEquals(35.0, telemetry.required("value").doubleValue());
            assertTrue(telemetry.required("deviation").isNull());
            assertTrue(telemetry.required("lowerBound").isNull());
            assertTrue(telemetry.required("upperBound").isNull());
            assertNull(channel.basicGet(QUEUE, true));
        }
    }

    @Test
    void pub02And03PersistsDuringOutageAndPublishesAfterRabbitRestarts() throws Exception {
        execRabbit("stop_app");
        UUID eventId;
        try {
            assertEquals(201, call("POST", "/api/users", userBody()).status());
            eventId = eventId();
            drain();
            assertEquals(1, outboxCount());
            assertEquals(1, count("SELECT count(*) FROM users"));
        } finally {
            execRabbit("start_app");
        }

        drain();
        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            received(channel, "user-registered", eventId, Set.of("userId", "username", "email"));
        }
        assertEquals(0, outboxCount());
    }

    @Test
    void pub04FreshCoreProcessReadsPendingEventsFromTheSameDatabase(@TempDir Path directory) throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID eventId = eventId();
        invoke(publisher(), "connect");
        invoke(publisher(), "disconnect");

        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), IotCoreMain.class.getName())
                .directory(directory.toFile()).redirectErrorStream(true)
                .redirectOutput(directory.resolve("core-process.log").toFile());
        configureCoreProcess(process);

        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            CompletableFuture<String> delivered = new CompletableFuture<>();
            channel.basicConsume(QUEUE, true,
                    (tag, message) -> delivered.complete(message.getProperties().getMessageId()),
                    tag -> delivered.completeExceptionally(new IllegalStateException("Test consumer cancelled")));
            Process child = process.start();
            try {
                assertEquals(eventId.toString(), delivered.get(20, TimeUnit.SECONDS));
                // The worker holds this row lock until the confirmed publication and DELETE commit.
                assertTrue(db.transaction(() -> {
                    db.update("SET LOCAL lock_timeout = '5s'");
                    return db.query("SELECT id FROM notification_outbox WHERE event_id=? FOR UPDATE",
                            row -> row.getLong(1), eventId).isEmpty();
                }));
            } finally {
                child.destroy();
                if (!child.waitFor(10, TimeUnit.SECONDS)) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    @ParameterizedTest(name = "confirm observed by publisher: {0}")
    @ValueSource(strings = {"timeout", "nack"})
    void pub05RetainsTheRowWhenConfirmDoesNotSucceed(String outcome) throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID pending = eventId();
        invoke(publisher(), "connect");
        // Send through the real broker, then replace only the confirm result seen by the publisher.
        var realChannel = afterBrokerConfirm(ignored -> {
            if (outcome.equals("timeout")) throw new TimeoutException("controlled lost confirm");
            return false;
        });

        drain();
        assertEquals(1, outboxCount());
        assertEquals(pending, eventId());
        assertFalse(realChannel.isOpen());
        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            received(channel, "user-registered", pending, Set.of("userId", "username", "email"));
        }
    }

    @Test
    void pub06RetriesWithSameIdAfterConfirmedPublishAndFailedDelete() throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID eventId = eventId();
        db.update("""
                CREATE FUNCTION reject_outbox_delete() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'test delete failure'; END; $$
                """);
        db.update("""
                CREATE TRIGGER fail_delete BEFORE DELETE ON notification_outbox
                FOR EACH ROW EXECUTE FUNCTION reject_outbox_delete()
                """);

        drain();
        assertEquals(1, outboxCount());
        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            received(channel, "user-registered", eventId, Set.of("userId", "username", "email"));
            db.update("DROP TRIGGER fail_delete ON notification_outbox");
            drain();
            received(channel, "user-registered", eventId, Set.of("userId", "username", "email"));
        }
        assertEquals(0, outboxCount());
    }

    @Test
    void pub07AConfirmDoesNotDeleteAMandatoryUnroutableMessage() throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        drain();
        try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
            assertNotNull(channel.basicGet(QUEUE, true));
            channel.queueUnbind(QUEUE, EXCHANGE, "notification.*");
            try {
                UUID newDevice = UUID.randomUUID();
                assertEquals(202, call("POST", "/api/devices", deviceBody(newDevice, 60)).status());
                UUID pending = eventId();
                var acknowledged = new AtomicBoolean();
                afterBrokerConfirm(ignored -> {
                    acknowledged.set(true);
                    return true;
                });
                drain();
                assertTrue(acknowledged.get(), "RabbitMQ must ACK the unroutable publish");
                assertEquals(1, outboxCount());
                assertEquals(pending, eventId());
                assertNull(channel.basicGet(QUEUE, true));
            } finally {
                channel.queueBind(QUEUE, EXCHANGE, "notification.*");
            }
        }
    }

    @Test
    void backoffCapsAndResetsAfterRecovery() throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID pending = eventId();
        Logger logger = workerLogger();
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            execRabbit("stop_app");
            try {
                for (long expected : new long[]{1, 2, 4, 8, 16, 30, 30}) {
                    assertEquals(expected, invoke(worker(), "drain"));
                    assertEquals(pending, eventId());
                }
            } finally {
                execRabbit("start_app");
            }
            List<ILoggingEvent> warnings = captured.list.stream()
                    .filter(event -> event.getLevel() == Level.WARN).toList();
            assertEquals(1, warnings.size());
            assertNotNull(warnings.getFirst().getThrowableProxy());
            assertTrue(warnings.getFirst().getFormattedMessage().contains(pending.toString()));
            assertTrue(warnings.getFirst().getFormattedMessage().contains("user-registered"));
            assertFalse(warnings.getFirst().getFormattedMessage().contains("owner@example.test"));

            assertEquals(1L, invoke(worker(), "drain"));
            assertEquals(0, outboxCount());
            assertTrue(captured.list.stream().anyMatch(event -> event.getLevel() == Level.INFO
                    && event.getFormattedMessage().contains("восстановлена")));
            try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
                received(channel, "user-registered", pending, Set.of("userId", "username", "email"));
            }
            assertEquals(1L, invoke(worker(), "drain"));

            execRabbit("stop_app");
            try {
                outbox.enqueue("user-registered", Map.of());
                assertEquals(1L, invoke(worker(), "drain"));
                assertEquals(2L, invoke(worker(), "drain"));
                assertEquals(1, captured.list.stream().filter(event -> event.getLevel() == Level.WARN).count());
            } finally {
                execRabbit("start_app");
            }
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void permanentUnencodableRoutingKeyRetainsBothRowsAndBlocksLaterEvent() throws Exception {
        outbox.enqueue("x".repeat(256), Map.of());
        UUID first = eventId();
        assertEquals(201, call("POST", "/api/users", userBody()).status());

        Logger logger = workerLogger();
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        logger.addAppender(captured);
        try {
            assertEquals(1L, invoke(worker(), "drain"));
            assertEquals(2L, invoke(worker(), "drain"));
            assertTrue(captured.list.stream().anyMatch(event -> event.getLevel() == Level.WARN
                    && event.getFormattedMessage().contains("Outbox заблокирован")
                    && event.getFormattedMessage().contains(first.toString())));
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }

        assertEquals(2, outboxCount());
        assertEquals(first, eventId());
        var executor = (ScheduledThreadPoolExecutor) field(worker(), "executor");
        outbox.start();
        long delay = executor.submit(() -> ((Delayed) executor.getQueue().element())
                .getDelay(TimeUnit.MILLISECONDS)).get(5, TimeUnit.SECONDS);
        assertTrue(delay > 1000 && delay <= 4000,
                "The third consecutive failure must schedule a four-second delay");
    }

    @Test
    void repeatedStartAndShutdownDuringConfirmCloseTheOnlyWorker() throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID pending = eventId();
        invoke(publisher(), "connect");
        var confirming = new CountDownLatch(1);
        var block = new CountDownLatch(1);
        Channel running = afterBrokerConfirm(ignored -> {
            confirming.countDown();
            if (!block.await(15, TimeUnit.SECONDS)) throw new TimeoutException("test confirm gate");
            return true;
        });
        try {
            outbox.start();
            assertTrue(confirming.await(10, TimeUnit.SECONDS));
            outbox.start();
            var executor = (ScheduledThreadPoolExecutor) field(worker(), "executor");
            assertTrue(executor.getQueue().isEmpty(), "A repeated start must not schedule another cycle");

            var interruptPreserved = new AtomicBoolean();
            Thread closer = Thread.ofPlatform().start(() -> {
                Thread.currentThread().interrupt();
                outbox.close();
                interruptPreserved.set(Thread.currentThread().isInterrupted());
            });
            assertTrue(closer.join(Duration.ofSeconds(8)));
            assertTrue(interruptPreserved.get());
            outbox.close();
            assertTrue(executor.isTerminated());
            assertFalse(running.isOpen());
            assertEquals(1, outboxCount());
            assertEquals(pending, eventId());
            try (var connection = factory().newConnection(); var channel = connection.createChannel()) {
                received(channel, "user-registered", pending, Set.of("userId", "username", "email"));
            }
        } finally {
            block.countDown();
        }
    }

    @Test
    void schedulingRejectionClosesPublisherAndKeepsTheRow() throws Exception {
        assertEquals(201, call("POST", "/api/users", userBody()).status());
        UUID pending = eventId();
        invoke(publisher(), "connect");
        var session = field(publisher(), "session");
        var channel = (Channel) field(session, "channel");
        var connection = (Connection) field(session, "connection");
        var socket = (Socket) field(session, "socket");
        var executor = (ScheduledThreadPoolExecutor) field(worker(), "executor");
        executor.shutdownNow();

        outbox.start();

        assertFalse(channel.isOpen());
        assertFalse(connection.isOpen());
        assertTrue(socket.isClosed());
        assertNull(field(publisher(), "session"));
        assertEquals(pending, eventId());
    }

    @Test
    void failedTopologyDeclarationClosesPartiallyOpenedConnection() throws Exception {
        String vhost = "outbox_bad_topology";
        execRabbit("add_vhost", vhost);
        try {
            execRabbit("set_permissions", "-p", vhost, "outbox_it", ".*", ".*", ".*");
            outbox.close();
            outbox = new NotificationOutbox(db, brokerUri() + "/" + vhost);
            var factory = factory();
            factory.setVirtualHost(vhost);
            try (var connection = factory.newConnection(); var channel = connection.createChannel()) {
                channel.exchangeDeclare(EXCHANGE, "direct", true);
                assertEquals(201, call("POST", "/api/users", userBody()).status());
                UUID pending = eventId();

                assertEquals(1L, invoke(worker(), "drain"));
                assertEquals(pending, eventId());
                assertNull(field(publisher(), "session"));
                assertFalse(execRabbit("list_connections", "client_properties")
                        .contains("iot-core-outbox"));

                channel.exchangeDelete(EXCHANGE);
                assertEquals(1L, invoke(worker(), "drain"));
                received(channel, "user-registered", pending, Set.of("userId", "username", "email"));
                assertEquals(0, outboxCount());
            }
        } finally {
            outbox.close();
            execRabbit("delete_vhost", vhost);
        }
    }

    @Test
    void shutdownClosesSocketBeforeRabbitHandshakeCompletes() throws Exception {
        try (var peer = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            peer.setSoTimeout(5000);
            outbox.close();
            outbox = new NotificationOutbox(db, "amqp://outbox_it:outbox_it@127.0.0.1:" + peer.getLocalPort());
            assertEquals(201, call("POST", "/api/users", userBody()).status());
            UUID pending = eventId();
            outbox.start();
            try (var socket = peer.accept()) {
                socket.setSoTimeout(2000);
                assertEquals(8, socket.getInputStream().readNBytes(8).length);
                assertTimeout(Duration.ofSeconds(3), outbox::close);
                assertEquals(-1, socket.getInputStream().read());
                var executor = (ScheduledThreadPoolExecutor) field(worker(), "executor");
                assertTrue(executor.isTerminated());
                assertEquals(pending, eventId());
            }
        }
    }

    @Test
    void concurrentCloseReleasesChannelConnectionAndSocketForBothCallers() throws Exception {
        invoke(publisher(), "connect");
        Object session = field(publisher(), "session");
        var channel = (Channel) field(session, "channel");
        var connection = (Connection) field(session, "connection");
        var socket = (Socket) field(session, "socket");
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var first = new CompletableFuture<Boolean>();
        var second = new CompletableFuture<Boolean>();
        for (var result : List.of(first, second)) {
            Thread.ofPlatform().daemon().start(() -> {
                try {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) throw new TimeoutException("close test gate");
                    outbox.close();
                    result.complete(!channel.isOpen() && !connection.isOpen() && socket.isClosed());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    result.completeExceptionally(e);
                } catch (RuntimeException | TimeoutException e) {
                    result.completeExceptionally(e);
                }
            });
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS));
        } finally {
            start.countDown();
        }
        assertTrue(first.get(8, TimeUnit.SECONDS));
        assertTrue(second.get(8, TimeUnit.SECONDS));
        outbox.close();
        assertNull(field(publisher(), "session"));
    }

    @Test
    void driverDiagnosticsDistinguishExpectedDisconnectsFromUnexpectedErrors() throws Exception {
        Object publisher = publisher();
        var factory = (ConnectionFactory) field(publisher, "factory");
        var handler = factory.getExceptionHandler();
        var loggers = List.of((Logger) LoggerFactory.getLogger(publisher.getClass()),
                (Logger) LoggerFactory.getLogger(com.rabbitmq.client.impl.ForgivingExceptionHandler.class));
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        loggers.forEach(logger -> logger.addAppender(captured));
        try {
            handler.handleUnexpectedConnectionDriverException(null, new SocketException("Connection reset"));
            handler.handleUnexpectedConnectionDriverException(null, new IllegalStateException("payload-marker"));
            assertEquals(List.of(Level.DEBUG, Level.ERROR),
                    captured.list.stream().map(ILoggingEvent::getLevel).toList());
            assertNotNull(captured.list.getLast().getThrowableProxy());
            assertTrue(captured.list.getLast().getThrowableProxy().getMessage().contains("IllegalStateException"));
            assertFalse(captured.list.getLast().getThrowableProxy().getMessage().contains("payload-marker"));
            assertTrue(captured.list.stream().noneMatch(event -> event.getFormattedMessage().contains("payload-marker")));
        } finally {
            loggers.forEach(logger -> logger.detachAppender(captured));
            captured.stop();
        }
    }

    private Logger workerLogger() throws Exception {
        return (Logger) LoggerFactory.getLogger(worker().getClass());
    }

    private Channel afterBrokerConfirm(Answer<Boolean> callback) throws Exception {
        Object session = field(publisher(), "session");
        var field = session.getClass().getDeclaredField("channel");
        field.setAccessible(true);
        var realChannel = (Channel) field.get(session);
        var observedChannel = mock(Channel.class, delegatesTo(realChannel));
        doAnswer(invocation -> {
            assertTrue(realChannel.waitForConfirms(invocation.getArgument(0)));
            return callback.answer(invocation);
        }).when(observedChannel).waitForConfirms(5000);
        field.set(session, observedChannel);
        return realChannel;
    }

    private UUID eventId() {
        return db.query("SELECT event_id FROM notification_outbox", row -> row.getObject(1, UUID.class)).getFirst();
    }

    private static JsonNode received(Channel channel, String type, UUID id, Set<String> expectedFields)
            throws Exception {
        GetResponse message = channel.basicGet(QUEUE, true);
        assertNotNull(message, type);
        assertEquals(EXCHANGE, message.getEnvelope().getExchange());
        assertEquals("notification." + type, message.getEnvelope().getRoutingKey());
        AMQP.BasicProperties properties = message.getProps();
        assertEquals(2, properties.getDeliveryMode());
        assertEquals("application/json", properties.getContentType());
        assertEquals(id.toString(), properties.getMessageId());
        JsonNode json = Json.MAPPER.readTree(message.getBody());
        assertEquals(1, json.required("version").intValue());
        assertTrue(json.required("version").isIntegralNumber());
        assertEquals(type, json.required("type").asText());
        assertEquals(id.toString(), json.required("eventId").asText());
        JsonNode payload = json.required("payload");
        var fields = new HashSet<String>();
        payload.fieldNames().forEachRemaining(fields::add);
        assertEquals(expectedFields, fields);
        return payload;
    }

    private String execRabbit(String... args) throws Exception {
        String[] command = new String[args.length + 1];
        command[0] = "rabbitmqctl";
        System.arraycopy(args, 0, command, 1, args.length);
        var result = rabbit.execInContainer(command);
        assertEquals(0, result.getExitCode(), result.getStdout() + result.getStderr());
        return result.getStdout();
    }

    private ConnectionFactory factory() throws Exception {
        var factory = new ConnectionFactory();
        factory.setUri(brokerUri());
        return factory;
    }

    private void drain() throws Exception {
        // Run one production cycle directly to inject broker failures at deterministic boundaries.
        invoke(worker(), "drain");
    }

    private Object worker() throws Exception {
        return field(outbox, "worker");
    }

    private Object publisher() throws Exception {
        return field(worker(), "publisher");
    }

    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static Object invoke(Object owner, String name) throws Exception {
        Method method = owner.getClass().getDeclaredMethod(name);
        method.setAccessible(true);
        return method.invoke(owner);
    }
}
