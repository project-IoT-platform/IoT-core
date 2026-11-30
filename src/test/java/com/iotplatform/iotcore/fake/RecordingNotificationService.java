package com.iotplatform.iotcore.fake;

import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.check.TelemetryCheckResult;
import com.iotplatform.iotcore.dto.DeviceDto;
import com.iotplatform.iotcore.dto.TelemetryDto;
import com.iotplatform.iotcore.dto.UserResponse;
import com.iotplatform.iotcore.service.NotificationService;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * NotificationService, который никуда не ходит по сети, а только запоминает вызовы.
 */
public class RecordingNotificationService extends NotificationService {
    public record BatteryEvent(UUID deviceId, BatteryCheckResult result) {}
    public record TelemetryEvent(TelemetryDto telemetry, TelemetryCheckResult result) {}

    public final List<DeviceDto> registered = new ArrayList<>();
    public final List<UserResponse> usersRegistered = new ArrayList<>();
    public final List<BatteryEvent> batteryLow = new ArrayList<>();
    public final List<TelemetryEvent> telemetryAlerts = new ArrayList<>();
    public final List<UUID> statusRequests = new ArrayList<>();

    public RecordingNotificationService() {
        super((type, body) -> { throw new AssertionError(type); });
    }

    @Override
    public void notifyDeviceRegistered(DeviceDto device) {
        registered.add(device);
    }

    @Override
    public void notifyUserRegistered(UserResponse user) {
        usersRegistered.add(user);
    }

    @Override
    public void batteryLow(UUID deviceId, BatteryCheckResult r) {
        batteryLow.add(new BatteryEvent(deviceId, r));
    }

    @Override
    public void telemetryAlert(TelemetryDto t, TelemetryCheckResult r) {
        telemetryAlerts.add(new TelemetryEvent(t, r));
    }

    @Override
    public void requestDeviceStatus(UUID deviceId) {
        statusRequests.add(deviceId);
    }
}
