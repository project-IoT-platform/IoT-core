package com.iotplatform.iotcore.http;

import com.iotplatform.iotcore.broker.NotificationOutbox;
import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.controller.*;
import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.repository.*;
import com.iotplatform.iotcore.service.*;
import org.junit.jupiter.api.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

abstract class OutboxRouterFixture {
    private static PostgreSQLContainer postgres;
    protected DatabaseUtils db;
    private String databaseUrl;
    protected ApiRouter router;
    protected NotificationOutbox outbox;

    @BeforeAll
    static void startPostgres() {
        postgres = new PostgreSQLContainer("postgres:16");
        postgres.start();
    }

    @AfterAll
    static void stopPostgres() {
        if (postgres != null) postgres.close();
    }

    @BeforeEach
    void wireRouter() {
        String database = "it_" + UUID.randomUUID().toString().replace("-", "");
        var admin = new DatabaseUtils(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        admin.update("CREATE DATABASE " + database);
        String url = postgres.getJdbcUrl();
        databaseUrl = url.replace("/" + postgres.getDatabaseName(), "/" + database);
        db = new DatabaseUtils(databaseUrl, postgres.getUsername(), postgres.getPassword());
        var devices = new PostgresDeviceRepository(db);
        var users = new PostgresUserRepository(db);
        var rules = new PostgresRuleRepository(db);
        outbox = new NotificationOutbox(db, brokerUri());
        var notifications = new NotificationService(outbox::enqueue);
        var settings = new NotificationSettingsService(db);
        var recovery = new PasswordRecovery(db, outbox::enqueue, recoveryKeys(), "http://127.0.0.1:3001/");
        var alerts = new AlertService((id, level) -> db.query(
                "SELECT notification_battery_limit FROM device WHERE id=?",
                r -> {
                    Integer limit = r.getObject(1, Integer.class);
                    return limit != null && level < limit
                            ? new BatteryCheckResult(true, level, limit - level, limit)
                            : BatteryCheckResult.normal();
                }, id).getFirst(), devices, notifications);
        db.initSchema();
        var deviceController = new DeviceController(new DeviceService(devices, users), notifications, alerts);
        var userController = new UserController(new UserService(users), notifications);
        router = new ApiRouter(
                deviceController, userController,
                new TelemetryController(
                        new TelemetryService(devices, new PostgresTelemetryRepository(db), new RuleEngine(rules)),
                        alerts),
                new NotificationController(notifications, settings),
                new RuleController(new RuleService(rules, devices)));
        router.setDatabase(db);
        router.setPasswordRecovery(recovery);
        router.setInternal(new InternalNotificationApi(db, "test-token", deviceController, userController,
                settings, recovery));
    }

    protected PasswordRecoveryKeys recoveryKeys() {
        return PasswordRecoveryKeys.fromEnvironment(java.util.Map.of());
    }

    protected void configureCoreProcess(ProcessBuilder process) {
        var env = process.environment();
        env.put("DB_URL", databaseUrl);
        env.put("DB_USER", postgres.getUsername());
        env.put("DB_PASSWORD", postgres.getPassword());
        env.put("RABBITMQ_URI", brokerUri());
        env.put("PORT", "0");
        env.put("NOTIFICATION_DATA_TOKEN", "test-token");
    }

    protected String brokerUri() {
        return "amqp://unused:unused@127.0.0.1:1";
    }

    protected long count(String sql, Object... args) {
        return db.query(sql, row -> row.getLong(1), args).getFirst();
    }

    protected long outboxCount() {
        return count("SELECT count(*) FROM notification_outbox");
    }

    protected UUID seedDevice() {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO device(id, name, device_state, charge_level, notification_battery_limit)
                VALUES (?, 'Initial device', 'ON', 60, 20)
                """, id);
        return id;
    }

    protected void seedNonStrictRule(UUID device) {
        UUID rule = UUID.randomUUID();
        db.update("INSERT INTO rule(id, telemetry_type, operator, value, is_strict) VALUES (?, 1, 'LE', 20, false)", rule);
        db.update("INSERT INTO device_to_rule(id, rule_id, device_id) VALUES (?, ?, ?)",
                UUID.randomUUID(), rule, device);
    }

    protected int updateBattery(UUID device, int level) {
        return call("PUT", "/api/devices/" + device, deviceBody(device, level)).status();
    }

    protected ApiRouter.Response call(String method, String path, String body) {
        return router.handle(method, path, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8));
    }

    protected static String userBody() {
        return """
                {"email":"owner@example.test","username":"owner","password":"password123"}
                """;
    }

    protected static String deviceBody(UUID device, int level) {
        return """
                {"deviceId":"%s","name":"Updated device","state":"ON","batteryLevel":%d}
                """.formatted(device, level);
    }

    protected static String telemetryBody(UUID device) {
        return """
                {"deviceId":"%s","time":"2026-11-26T00:00:00Z","telemetryType":1,"value":35}
                """.formatted(device);
    }
}
