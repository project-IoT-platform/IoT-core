package com.iotplatform.iotcore;

import com.iotplatform.iotcore.controller.*;
import com.iotplatform.iotcore.broker.NotificationOutbox;
import com.iotplatform.iotcore.http.InternalNotificationApi;
import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.http.HttpApi;
import com.iotplatform.iotcore.repository.*;
import com.iotplatform.iotcore.service.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Точка входа IoT Core.
 * Собирает слои приложения (БД, репозитории, сервисы, контроллеры) и запускает HTTP-сервер.
 */
public class IotCoreMain {
    private static final Logger log = LoggerFactory.getLogger(IotCoreMain.class);

    /**
     * Запускает IoT Core.
     * Порт берётся из переменной окружения {@code PORT} (по умолчанию 8082).
     * Параметры БД читаются из {@code /db.properties},
     * затем выполняется {@code schema.sql}, создаются репозитории, сервисы и контроллеры, поднимается {@link com.iotplatform.iotcore.http.HttpApi}.
     *
     * @param args аргументы командной строки, не используются
     * @throws NumberFormatException если {@code PORT} задан не числом
     * @throws RuntimeException если не удалось прочитать {@code db.properties} или выполнить {@code schema.sql}
     * @throws IllegalStateException если HTTP-сервер не смог занять порт
     */
    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8082"));
        DatabaseUtils databaseUtils = DatabaseUtils.fromProperties("/db.properties");
        databaseUtils.initSchema();
        log.info("Database schema initialized");
        DeviceRepository deviceRepository = new PostgresDeviceRepository(databaseUtils);
        UserRepository userRepository = new PostgresUserRepository(databaseUtils);
        TelemetryRepository telemetryRepository = new PostgresTelemetryRepository(databaseUtils);
        RuleRepository ruleRepository = new PostgresRuleRepository(databaseUtils);
        RuleEngine ruleEngine = new RuleEngine(ruleRepository);

        NotificationOutbox outbox = new NotificationOutbox(databaseUtils,
                System.getenv().getOrDefault("RABBITMQ_URI", "amqp://guest:guest@localhost:5672"));
        NotificationService notificationService = new NotificationService(outbox::enqueue);
        var settings = new NotificationSettingsService(databaseUtils);
        var resetKeys = PasswordRecoveryKeys.fromEnvironment(System.getenv());
        if (!resetKeys.isConfigured()) log.warn("Issuing password reset requests is disabled: no keyring configured");
        var recovery = new PasswordRecovery(databaseUtils, outbox::enqueue, resetKeys,
                System.getenv().getOrDefault("IOT_FRONTEND_URL", "http://127.0.0.1:3001/"));

        DeviceService deviceService = new DeviceService(deviceRepository, userRepository);
        UserService userService = new UserService(userRepository);
        TelemetryService telemetryService = new TelemetryService(deviceRepository, telemetryRepository, ruleEngine);
        RuleService ruleService = new RuleService(ruleRepository, deviceRepository);
        AlertService alertService = new AlertService((id, level) -> databaseUtils.query("SELECT notification_battery_limit FROM device WHERE id=?",
                        r -> { Integer limit = r.getObject(1, Integer.class); return limit != null && level < limit
                                ? new BatteryCheckResult(true, level, limit - level, limit) : BatteryCheckResult.normal(); }, id)
                .stream().findFirst().orElseGet(BatteryCheckResult::normal),
                deviceRepository, notificationService);

        DeviceController devices = new DeviceController(deviceService, notificationService, alertService);
        UserController users = new UserController(userService, notificationService);
        HttpApi api = new HttpApi(port, devices, users,
                new TelemetryController(telemetryService, alertService),
                new NotificationController(notificationService, settings),
                new RuleController(ruleService));
        api.setDatabase(databaseUtils);
        api.setPasswordRecovery(recovery);
        api.setInternalNotifications(new InternalNotificationApi(databaseUtils, System.getenv("NOTIFICATION_DATA_TOKEN"),
                devices, users, settings, recovery));
        api.start();

        var cleanup = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("password-recovery-cleanup").factory());
        cleanup.scheduleWithFixedDelay(() -> {
            try {
                recovery.purgeExpired();
            } catch (RuntimeException e) {
                log.warn("Password recovery cleanup failed: {}", e.getClass().getSimpleName());
            }
        }, 0, 1, TimeUnit.MINUTES);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            cleanup.shutdownNow();
            outbox.close();
            try {
                if (!cleanup.awaitTermination(2, TimeUnit.SECONDS)) {
                    log.warn("Password recovery cleanup shutdown timed out");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "core-notification-shutdown"));
        outbox.start();
    }
}