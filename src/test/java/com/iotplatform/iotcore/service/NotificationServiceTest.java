package com.iotplatform.iotcore.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.iotplatform.iotcore.check.BatteryCheckResult;
import com.iotplatform.iotcore.check.TelemetryCheckResult;
import com.iotplatform.iotcore.dto.DeviceDto;
import com.iotplatform.iotcore.dto.TelemetryDto;
import com.iotplatform.iotcore.dto.UserResponse;
import com.iotplatform.iotcore.http.Json;
import com.iotplatform.iotcore.model.UserRole;
import com.iotplatform.iotcore.model.DeviceState;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Проверяет полезную нагрузку событий, передаваемых в Outbox. */
class NotificationServiceTest {
    record Received(String path, String body) {}

    private final BlockingQueue<Received> received = new LinkedBlockingQueue<>();
    private final NotificationService service = new NotificationService(
            (type, payload) -> received.add(new Received(type, Json.MAPPER.valueToTree(payload).toString())));

    private Received next() throws InterruptedException {
        Received r = received.poll(5, TimeUnit.SECONDS);
        assertNotNull(r, "сервис уведомлений не получил запрос");
        return r;
    }

    // ---------- события ----------

    @Test
    void deviceRegisteredEventHasDeviceDetails() throws Exception {
        UUID id = UUID.randomUUID();
        service.notifyDeviceRegistered(new DeviceDto(id, null, "Термометр", "Acme", 5, DeviceState.ON, null, null));

        Received r = next();
        assertEquals("device-registered", r.path());
        assertTrue(r.body().contains(id.toString()));
        assertTrue(r.body().contains("\"batteryLevel\":5"));
    }

    @Test
    void userRegisteredEventHasIdAndEmail() throws Exception {
        UUID id = UUID.randomUUID();
        service.notifyUserRegistered(new UserResponse(id, "vera", "v@x.ru", null, null, UserRole.GUEST));
        Received r = next();
        assertEquals("user-registered", r.path());
        Map<String, Object> body = Json.MAPPER.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
        assertEquals(id.toString(), body.get("userId"));
        assertEquals("v@x.ru", body.get("email"));
        assertEquals("vera", body.get("username"));
    }

    @Test
    void batteryLowEventCarriesCheckResult() throws Exception {
        UUID id = UUID.randomUUID();
        service.batteryLow(id, new BatteryCheckResult(true, 12, 8, 20));
        Received r = next();
        assertEquals("battery-low", r.path());
        Map<String, Object> body = Json.MAPPER.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
        assertEquals(id.toString(), body.get("deviceId"));
        assertEquals(12, body.get("batteryLevel"));
        assertEquals(8, body.get("belowBy"));
        assertEquals(20, body.get("lowerBound"));
    }

    @Test
    void telemetryAlertEventCarriesCheckResultAndIsoTime() throws Exception {
        UUID id = UUID.randomUUID();
        service.telemetryAlert(new TelemetryDto(id, Instant.parse("2026-11-06T12:00:00Z"), (short) 1, 15.0),
                new TelemetryCheckResult(true, 15.0, -3.0, 18.0, null));
        Received r = next();
        assertEquals("telemetry-alert", r.path());
        Map<String, Object> body = Json.MAPPER.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
        assertEquals("2026-11-06T12:00:00Z", body.get("time"));
        assertEquals(1, body.get("telemetryType"));
        assertEquals(15.0, body.get("value"));
        assertEquals(-3.0, body.get("deviation"));
        assertEquals(18.0, body.get("lowerBound"));
        assertNull(body.get("upperBound"));
        assertTrue(body.containsKey("upperBound"));
    }

    @Test
    void outboxFailurePropagatesForRollback() {
        NotificationService broken = new NotificationService(
                (type, payload) -> { throw new IllegalStateException("outbox failure"); });
        assertThrows(IllegalStateException.class, () -> broken.notifyDeviceRegistered(
                new DeviceDto(UUID.randomUUID(), null, "n", "m", 5, DeviceState.ON, null, null)));
    }

    @Test
    void statusEventContainsOnlyTheRequestedDeviceId() throws Exception {
        UUID id = UUID.randomUUID();
        service.requestDeviceStatus(id);
        Received message = next();
        assertEquals("device-status-requested", message.path());
        assertEquals(Map.of("deviceId", id.toString()), Json.MAPPER.readValue(message.body(),
                new TypeReference<Map<String, String>>() {}));
    }
}
