package com.iotplatform.iotcore.service;

import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.check.TelemetryCheckResult;
import com.iotplatform.iotcore.dto.DeviceDto;
import com.iotplatform.iotcore.dto.TelemetryDto;
import com.iotplatform.iotcore.dto.UserResponse;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;

/** Формирует события для Transactional Outbox. */
public class NotificationService {

    /**
     * Общие значения нормы и допустимого отклонения.
     *
     * @param norm норма
     * @param deviation допустимое отклонение
     */
    public record Settings(Double norm, Double deviation) {}

    private final BiConsumer<String, Object> events;
    public NotificationService(BiConsumer<String, Object> events) {
        this.events = Objects.requireNonNull(events);
    }

    /**
     * Сообщает сервису уведомлений, что устройство зарегистрировано.
     *
     * @param device данные устройства
     */
    public void notifyDeviceRegistered(DeviceDto device) {
        // Registration confirmation is shown in the UI; no notification event.
    }

    /**
     * Сообщает сервису уведомлений о новом пользователе, чтобы тот отправил письмо с его id
     *.
     *
     * @param user сохранённый пользователь
     */
    public void notifyUserRegistered(UserResponse user) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userId", user.id());
        body.put("username", user.username());
        body.put("email", user.email());
        events.accept("user-registered", body);
    }

    /**
     * Сообщает о заряде ниже нормы.
     *
     * @param deviceId идентификатор устройства
     * @param r результат проверки заряда
     */
    public void batteryLow(UUID deviceId, BatteryCheckResult r) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("deviceId", deviceId);
        body.put("batteryLevel", r.batteryLevel());
        body.put("belowBy", r.belowBy());
        body.put("lowerBound", r.lowerBound());
        events.accept("battery-low", body);
    }

    /**
     * Сообщает о показании вне нормы.
     * Если в результате проверки нет значения, берётся значение из показания.
     *
     * @param t показание
     * @param r результат проверки на норму
     */
    public void telemetryAlert(TelemetryDto t, TelemetryCheckResult r) {
        telemetryAlert(t,r,null,null,null);
    }
    public void telemetryAlert(TelemetryDto t, TelemetryCheckResult r, UUID episode, Double norm, String operator) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("episodeId",episode); body.put("norm",norm); body.put("operator",operator);
        body.put("deviceId", t.deviceId());
        body.put("time", t.time());
        body.put("telemetryType", t.telemetryType());
        body.put("value", r.value() != null ? r.value() : t.value());
        body.put("deviation", r.deviation());
        body.put("lowerBound", r.lowerBound());
        body.put("upperBound", r.upperBound());
        events.accept("telemetry-alert", body);
    }

    public void requestDeviceStatus(UUID deviceId) {
        // Automatic device status notifications disabled.
    }
}
