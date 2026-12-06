package com.iotplatform.iotcore.service;

import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.check.BatteryChecker;
import com.iotplatform.iotcore.check.TelemetryCheckResult;
import com.iotplatform.iotcore.dto.TelemetryDto;
import com.iotplatform.iotcore.repository.DeviceRepository;

import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Формирует события о нарушениях правил и разряде в транзакции записи данных.
 */
public class AlertService {
    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final BatteryChecker batteryChecker;
    private final DeviceRepository devices;
    private final NotificationService notifications;
    private com.iotplatform.iotcore.db.DatabaseUtils db;
    private com.iotplatform.iotcore.repository.RuleRepository rules;
    public void configureEpisodes(com.iotplatform.iotcore.db.DatabaseUtils db, com.iotplatform.iotcore.repository.RuleRepository rules) {
        this.db = db; this.rules = rules;
    }

    /**
     * Создаёт сервис.
     *
     * @param batteryChecker проверка заряда батареи
     * @param devices хранилище устройств (хранит флаг «уведомление о заряде уже отправлено»)
     * @param notifications клиент сервиса уведомлений
     */
    public AlertService(BatteryChecker batteryChecker,
                        DeviceRepository devices, NotificationService notifications) {
        this.batteryChecker = batteryChecker;
        this.devices = devices;
        this.notifications = notifications;
    }

    public void onTelemetry(TelemetryDto telemetry, Map<String, String> ruleViolations) {
        if (db != null) {
            db.transaction(() -> {
                db.query("SELECT id FROM device WHERE id=? FOR UPDATE", r -> r.getObject(1), telemetry.deviceId());
                for (var rule : rules.findByDeviceId(telemetry.deviceId())) {
                    if (rule.strict() || !rule.telemetryType().equals(telemetry.telemetryType())) continue;
                    if (rule.operator().test(telemetry.value(), rule.value())) {
                        db.update("DELETE FROM telemetry_episode WHERE device_id=? AND rule_id=?", telemetry.deviceId(), rule.id());
                        continue;
                    }
                    double delta = telemetry.value() - rule.value();
                    String direction = delta < 0 ? "below" : delta > 0 ? "above" : "equal";
                    String signature = rule.operator().name()+":"+rule.value()+":"+direction;
                    UUID episode = db.query("""
                        INSERT INTO telemetry_episode(device_id,rule_id,episode_id,signature,last_seen) VALUES (?,?,?,?,?)
                        ON CONFLICT(device_id,rule_id) DO UPDATE SET
                        episode_id=CASE WHEN telemetry_episode.signature=excluded.signature AND excluded.last_seen>=telemetry_episode.last_seen AND excluded.last_seen<=telemetry_episode.last_seen+interval '30 seconds' THEN telemetry_episode.episode_id ELSE excluded.episode_id END,
                        signature=excluded.signature,last_seen=excluded.last_seen RETURNING episode_id
                        """, r -> r.getObject(1,UUID.class), telemetry.deviceId(),rule.id(),UUID.randomUUID(),signature,telemetry.time()).get(0);
                    notifications.telemetryAlert(telemetry, new TelemetryCheckResult(true,telemetry.value(),delta,
                        delta<0 ? rule.value():null,delta>0 ? rule.value():null),episode,rule.value(),rule.operator().getSymbol());
                }
                return null;
            });
            return;
        }
        if (ruleViolations == null || ruleViolations.isEmpty()) return;

        log.info("Telemetry violates rules: device {}, type {}, {}",
                telemetry.deviceId(), telemetry.telemetryType(), ruleViolations);
        notifications.telemetryAlert(telemetry,
                new TelemetryCheckResult(true, telemetry.value(), null, null, null));
    }

    public void onBattery(UUID deviceId, Integer batteryLevel) {
        if (deviceId == null || batteryLevel == null) return;

        BatteryCheckResult result = batteryChecker.check(deviceId, batteryLevel);
        if (!result.low()) {
            devices.enableBatteryNotification(deviceId);
        } else if (devices.disableBatteryNotification(deviceId)) {
            notifications.batteryLow(deviceId, result);
        }
    }
}