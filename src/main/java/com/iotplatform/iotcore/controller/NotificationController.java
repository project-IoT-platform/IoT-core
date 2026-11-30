package com.iotplatform.iotcore.controller;

import com.iotplatform.iotcore.dto.DeviceDto;
import com.iotplatform.iotcore.service.NotificationService;
import com.iotplatform.iotcore.service.NotificationService.Settings;
import com.iotplatform.iotcore.service.NotificationSettingsService;

import java.util.Map;

/** Запрашивает отправку статуса устройства и управляет общими настройками уведомлений. */
public class NotificationController {
    private final NotificationService notifications;
    private final NotificationSettingsService settings;

    public NotificationController(NotificationService notifications, NotificationSettingsService settings) {
        this.notifications = notifications;
        this.settings = settings;
    }

    public Map<String, Object> requestDeviceStatus(DeviceDto device) {
        notifications.requestDeviceStatus(device.getDeviceId());
        return Map.of("deviceId", device.getDeviceId(), "state", device.getState());
    }

    public Settings getSettings() {
        return settings.getDefaults();
    }

    public Settings updateSettings(Settings patch) {
        return settings.updateDefaults(patch);
    }
}
