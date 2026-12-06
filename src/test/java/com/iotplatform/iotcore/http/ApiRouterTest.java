package com.iotplatform.iotcore.http;

import com.fasterxml.jackson.core.type.TypeReference;
import com.iotplatform.iotcore.controller.DeviceController;
import com.iotplatform.iotcore.controller.NotificationController;
import com.iotplatform.iotcore.controller.RuleController;
import com.iotplatform.iotcore.controller.TelemetryController;
import com.iotplatform.iotcore.controller.UserController;
import com.iotplatform.iotcore.entity.DeviceEntity;
import com.iotplatform.iotcore.entity.RuleEntity;
import com.iotplatform.iotcore.exception.DatabaseException;
import com.iotplatform.iotcore.fake.FakeDeviceRepository;
import com.iotplatform.iotcore.fake.FakeRuleRepository;
import com.iotplatform.iotcore.fake.FakeTelemetryRepository;
import com.iotplatform.iotcore.fake.FakeUserRepository;
import com.iotplatform.iotcore.fake.RecordingNotificationService;
import com.iotplatform.iotcore.model.DeviceState;
import com.iotplatform.iotcore.model.RuleOperator;
import com.iotplatform.iotcore.service.AlertService;
import com.iotplatform.iotcore.service.DeviceService;
import com.iotplatform.iotcore.service.RuleEngine;
import com.iotplatform.iotcore.service.RuleService;
import com.iotplatform.iotcore.service.TelemetryService;
import com.iotplatform.iotcore.service.UserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** Маршрутизация и коды ответов: от «сырых» method/uri/body до статуса и JSON. */
class ApiRouterTest {
    private FakeDeviceRepository devices;
    private FakeUserRepository users;
    private FakeTelemetryRepository telemetry;
    private FakeRuleRepository rules;
    private RecordingNotificationService notifications;
    private ApiRouter router;

    @BeforeEach
    void setUp() {
        devices = new FakeDeviceRepository();
        users = new FakeUserRepository();
        telemetry = new FakeTelemetryRepository();
        rules = new FakeRuleRepository();
        notifications = new RecordingNotificationService();
        router = routerWith(devices);
    }

    private ApiRouter routerWith(FakeDeviceRepository deviceRepo) {
        AlertService alerts = new AlertService((id, level) -> com.iotplatform.iotcore.check.BatteryCheckResult.normal(),
                deviceRepo, notifications);
        return new ApiRouter(
                new DeviceController(new DeviceService(deviceRepo, users), notifications, alerts),
                new UserController(new UserService(users), notifications),
                new TelemetryController(new TelemetryService(deviceRepo, telemetry, new RuleEngine(rules)), alerts),
                new NotificationController(notifications, null),
                new RuleController(new RuleService(rules, deviceRepo)));
    }

    private ApiRouter.Response call(String method, String uri, String body) {
        return router.handle(method, uri, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Object> json(ApiRouter.Response r) throws Exception {
        assertNotNull(r.body(), "ожидали JSON в ответе");
        return Json.MAPPER.readValue(r.body(), new TypeReference<Map<String, Object>>() {});
    }

    @Test
    void createdDeviceAppearsInOwnerListAndSearch() throws Exception {
        var registration = call("POST", "/api/users",
                "{\"email\":\"owner@example.org\",\"password\":\"password123\"}");
        assertEquals(201, registration.status());
        var owner = users.findByEmail("owner@example.org").orElseThrow().getId();
        UUID id = UUID.randomUUID();
        var created = call("POST", "/api/devices", """
                {"deviceId":"%s","userId":"%s","name":"Room Sensor","state":"OFF"}
                """.formatted(id, owner));
        assertEquals(202, created.status());
        var list = call("GET", "/api/devices?userId=" + owner + "&limit=11&offset=0", null);
        assertEquals(200, list.status());
        assertEquals(id.toString(), Json.MAPPER.readTree(list.body()).get(0).get("deviceId").asText());
        assertEquals(1, Json.MAPPER.readTree(call("GET",
                "/api/devices?userId=" + owner + "&search=ROOM+sensor", null).body()).size());
        assertEquals(0, Json.MAPPER.readTree(call("GET",
                "/api/devices?userId=" + UUID.randomUUID(), null).body()).size());
        assertEquals(0, Json.MAPPER.readTree(call("GET",
                "/api/devices?userId=" + owner + "&offset=1", null).body()).size());
    }

    @Test
    void latestTelemetryReturnsNewestReadingPerType() throws Exception {
        UUID id = existingDevice();
        String path = "/api/devices/" + id + "/telemetry/latest";
        assertEquals(0, Json.MAPPER.readTree(call("GET", path, null).body()).size());
        for (int i : new int[]{2, 1, 3}) {
            assertEquals(202, call("POST", "/api/telemetry", """
                    {"deviceId":"%s","time":"2026-11-26T00:00:0%dZ","telemetryType":%d,"value":%d}
                    """.formatted(id, i, i == 3 ? 2 : 1, i)).status());
        }
        var result = call("GET", path, null);
        assertEquals(200, result.status());
        var rows = Json.MAPPER.readTree(result.body());
        assertEquals(2, rows.size());
        assertEquals(2, rows.get(0).get("value").asInt());
        assertEquals(3, rows.get(1).get("value").asInt());
        assertEquals(404, call("GET", "/api/devices/" + UUID.randomUUID() + "/telemetry/latest", null).status());
    }

    @Test
    void validatesPhoneOnRegistrationAndProfileUpdate() throws Exception {
        var invalid = call("POST", "/api/users", """
                {"email":"phone@example.org","password":"password123","phone":"876"}
                """);
        assertEquals(400, invalid.status());
        assertTrue(json(invalid).containsKey("phone"));
        var created = call("POST", "/api/users", """
                {"email":"phone@example.org","password":"password123"}
                """);
        assertEquals(201, created.status());
        var user = users.findByEmail("phone@example.org").orElseThrow();
        user.setConfirmed(true);
        String path = "/api/users/" + user.getId();
        for (String phone : new String[]{"+79001234567", "89001234567"}) {
            var updated = call("PUT", path, "{\"phone\":\"" + phone + "\"}");
            assertEquals(200, updated.status());
            assertEquals(phone, json(updated).get("phone"));
        }
        for (String phone : new String[]{"876", "7900123456", "790012345678", "7+9001234567", "+7 9001234567", ""}) {
            var rejected = call("PUT", path, "{\"phone\":\"" + phone + "\"}");
            assertEquals(400, rejected.status());
            assertTrue(json(rejected).containsKey("phone"));
        }
        assertEquals("89001234567", json(call("GET", path, null)).get("phone"));
    }

    private UUID existingDevice() {
        UUID id = UUID.randomUUID();
        devices.save(new DeviceEntity(id, null, "Термометр", null, 50, "Acme", DeviceState.ON, null));
        return id;
    }

    // ---------- адреса ----------

    @Test
    void unknownPathsGive404() {
        assertEquals(404, call("GET", "/", null).status());
        assertEquals(404, call("GET", "/api", null).status());
        assertEquals(404, call("GET", "/api/cats", null).status());
        assertEquals(404, call("GET", "/other/devices", null).status());
        assertEquals(404, call("GET", "/api/devices/" + UUID.randomUUID() + "/extra", null).status());
        assertEquals(404, call("GET", "/api/notifications", null).status());
    }

    @Test
    void badUuidInPathGives400() throws Exception {
        ApiRouter.Response r = call("GET", "/api/devices/not-a-uuid", null);
        assertEquals(400, r.status());
        assertTrue(json(r).containsKey("id"));
    }

    @Test
    void malformedUriGives400() {
        assertEquals(400, call("GET", "/api/devices/a b", null).status());
    }

    @Test
    void trailingSlashAndQueryAreIgnored() {
        UUID id = existingDevice();
        assertEquals(200, call("GET", "/api/devices/" + id + "/", null).status());
        assertEquals(200, call("GET", "/api/devices/" + id + "?x=1", null).status());
    }

    @Test
    void wrongMethodGives405() {
        assertEquals(400, call("GET", "/api/devices", null).status());
        assertEquals(405, call("PATCH", "/api/devices/" + UUID.randomUUID(), null).status());
        assertEquals(405, call("POST", "/api/users/" + UUID.randomUUID(), "{}").status());
        assertEquals(405, call("GET", "/api/telemetry", null).status());
        assertEquals(405, call("POST", "/api/telemetry/" + UUID.randomUUID(), "{}").status());
        assertEquals(405, call("DELETE", "/api/notifications/settings", null).status());
        assertEquals(405, call("DELETE", "/api/notifications/devices/" + UUID.randomUUID() + "/status", null).status());
    }

    // ---------- устройства ----------

    @Test
    void registerDeviceGives202() {
        UUID id = UUID.randomUUID();
        ApiRouter.Response r = call("POST", "/api/devices",
                "{\"deviceId\":\"" + id + "\",\"name\":\"Датчик\",\"state\":\"ON\",\"batteryLevel\":10}");
        assertEquals(202, r.status());
        assertNull(r.body());
        assertTrue(devices.existsById(id));
        assertEquals(1, notifications.registered.size());
    }

    @Test
    void getDeviceReturnsJson() throws Exception {
        UUID id = existingDevice();
        ApiRouter.Response r = call("GET", "/api/devices/" + id, null);
        assertEquals(200, r.status());
        Map<String, Object> body = json(r);
        assertEquals(id.toString(), body.get("deviceId"));
        assertEquals("Термометр", body.get("name"));
        assertEquals("ON", body.get("state"));
    }

    @Test
    void lastDataTimeIsIsoStringNotNumber() throws Exception {
        UUID id = UUID.randomUUID();
        devices.save(new DeviceEntity(id, null, "n", Instant.parse("2026-11-06T12:00:00Z"),
                null, "m", DeviceState.ON, null));
        assertEquals("2026-11-06T12:00:00Z", json(call("GET", "/api/devices/" + id, null)).get("lastDataTime"));
    }

    @Test
    void getMissingDeviceGives404() throws Exception {
        ApiRouter.Response r = call("GET", "/api/devices/" + UUID.randomUUID(), null);
        assertEquals(404, r.status());
        assertTrue(json(r).get("error").toString().contains("Устройство не найдено"));
    }

    @Test
    void updateDeviceGives200() throws Exception {
        UUID id = existingDevice();
        ApiRouter.Response r = call("PUT", "/api/devices/" + id,
                "{\"name\":\"Новое имя\",\"state\":\"OFF\"}");
        assertEquals(200, r.status());
        assertEquals("Новое имя", json(r).get("name"));
        assertEquals(DeviceState.OFF, devices.rows.get(id).getState());
    }

    @Test
    void deleteDeviceGives204() {
        UUID id = existingDevice();
        ApiRouter.Response r = call("DELETE", "/api/devices/" + id, null);
        assertEquals(204, r.status());
        assertNull(r.body());
        assertEquals(404, call("DELETE", "/api/devices/" + id, null).status());
    }

    @Test
    void invalidDeviceGives400WithFieldErrors() throws Exception {
        ApiRouter.Response r = call("POST", "/api/devices", "{\"batteryLevel\":150}");
        assertEquals(400, r.status());
        Map<String, Object> errors = json(r);
        assertTrue(errors.containsKey("deviceId"));
        assertTrue(errors.containsKey("name"));
        assertTrue(errors.containsKey("state"));
        assertTrue(errors.containsKey("batteryLevel"));
    }

    @Test
    void brokenJsonGives400() throws Exception {
        ApiRouter.Response r = call("POST", "/api/devices", "{not json");
        assertEquals(400, r.status());
        assertTrue(json(r).get("error").toString().startsWith("Некорректный JSON"));
    }

    @Test
    void unknownEnumValueGives400() {
        assertEquals(400, call("POST", "/api/devices",
                "{\"deviceId\":\"" + UUID.randomUUID() + "\",\"name\":\"n\",\"state\":\"BROKEN\"}").status());
    }

    @Test
    void emptyOrNullBodyGives400() throws Exception {
        ApiRouter.Response empty = call("POST", "/api/devices", "");
        assertEquals(400, empty.status());
        assertTrue(json(empty).containsKey("body"));

        assertEquals(400, call("POST", "/api/devices", "null").status());
        assertEquals(400, router.handle("POST", "/api/devices", null).status());
    }

    @Test
    void unknownJsonFieldsAreIgnored() {
        assertEquals(202, call("POST", "/api/devices",
                "{\"deviceId\":\"" + UUID.randomUUID() + "\",\"name\":\"n\",\"state\":\"ON\",\"color\":\"red\"}").status());
    }

    // ---------- пользователи ----------

    @Test
    void createUserGives201WithoutPasswordInResponse() throws Exception {
        ApiRouter.Response r = call("POST", "/api/users",
                "{\"email\":\"V@X.ru\",\"password\":\"password123\",\"dateOfBirth\":\"2005-03-01\"}");
        assertEquals(201, r.status());
        Map<String, Object> body = json(r);
        assertEquals(Map.of("status", "PENDING_CONFIRMATION"), body);
        var user = users.findByEmail("v@x.ru").orElseThrow();
        assertEquals("v@x.ru", user.getEmail());
        assertEquals("GUEST", user.getRole().name());
        assertEquals(java.time.LocalDate.of(2005, 3, 1), user.getDateOfBirth());
        assertFalse(user.isConfirmed());
        assertFalse(body.containsKey("password"));
        assertFalse(body.containsKey("passwordHash"));
    }

    @Test
    void userFlow() throws Exception {
        assertEquals(201, call("POST", "/api/users",
                "{\"email\":\"v@x.ru\",\"password\":\"password123\"}").status());
        var user = users.findByEmail("v@x.ru").orElseThrow();
        user.setConfirmed(true);
        String id = user.getId().toString();

        assertEquals(200, call("GET", "/api/users/" + id, null).status());

        ApiRouter.Response upd = call("PUT", "/api/users/" + id, "{\"username\":\"Вера\"}");
        assertEquals(200, upd.status());
        assertEquals("Вера", json(upd).get("username"));

        assertEquals(400, call("PUT", "/api/users/" + id, "{\"email\":\"other@x.ru\"}").status());

        assertEquals(204, call("DELETE", "/api/users/" + id, null).status());
        assertEquals(404, call("GET", "/api/users/" + id, null).status());
    }

    @Test
    void duplicateEmailGives400() {
        call("POST", "/api/users", "{\"email\":\"v@x.ru\",\"password\":\"password123\"}");
        assertEquals(400, call("POST", "/api/users", "{\"email\":\"v@x.ru\",\"password\":\"password123\"}").status());
    }

    // ---------- телеметрия ----------

    @Test
    void telemetryGives202() {
        UUID id = existingDevice();
        ApiRouter.Response r = call("POST", "/api/telemetry",
                "{\"deviceId\":\"" + id + "\",\"time\":\"2026-11-06T12:00:00Z\",\"telemetryType\":1,\"value\":22.5}");
        assertEquals(202, r.status());
        assertEquals(1, telemetry.rows.size());
        assertEquals(Instant.parse("2026-11-06T12:00:00Z"), devices.rows.get(id).getLastDataTime());
    }

    @Test
    void strictRuleGives400AndIsNotSaved() throws Exception {
        UUID id = existingDevice();
        RuleEntity rule = rules.add(id, 2, RuleOperator.LE, 100.0, true);

        ApiRouter.Response r = call("POST", "/api/telemetry",
                "{\"deviceId\":\"" + id + "\",\"time\":\"2026-11-06T12:00:00Z\",\"telemetryType\":2,\"value\":120}");

        assertEquals(400, r.status());
        assertEquals("значение 120.0 нарушает правило: должно быть <= 100.0", json(r).get("rule_" + rule.id()));
        assertTrue(telemetry.rows.isEmpty());
    }

    @Test
    void softRuleGives202AndIsSaved() {
        UUID id = existingDevice();
        rules.add(id, 3, RuleOperator.LE, 30.0, false);
        assertEquals(202, call("POST", "/api/telemetry",
                "{\"deviceId\":\"" + id + "\",\"time\":\"2026-11-06T12:00:00Z\",\"telemetryType\":3,\"value\":35}")
                .status());
        assertEquals(1, telemetry.rows.size());
    }

    @Test
    void createUserSendsRegistrationEvent() {
        call("POST", "/api/users", "{\"email\":\"v@x.ru\",\"password\":\"password123\"}");
        assertEquals(1, notifications.usersRegistered.size());
        assertEquals("v@x.ru", notifications.usersRegistered.get(0).email());
    }

    @Test
    void loginAuthenticatesExistingHashAndReturnsId() throws Exception {
        var created = call("POST", "/api/users",
                "{\"email\":\"login@example.org\",\"password\":\"password123\"}");
        assertEquals(201, created.status());
        var user = users.findByEmail("login@example.org").orElseThrow();
        var pending = call("POST", "/api/login",
                "{\"email\":\"login@example.org\",\"password\":\"password123\"}");
        assertEquals(403, pending.status());
        assertEquals("EMAIL_NOT_CONFIRMED", json(pending).get("error"));

        user.setConfirmed(true);
        var login = call("POST", "/api/login",
                "{\"email\":\" LOGIN@example.org \",\"password\":\"password123\"}");
        assertEquals(200, login.status());
        assertEquals(Map.of("id", user.getId().toString()), json(login));
    }

    @Test
    void loginRejectsWrongPasswordAndUnknownEmail() {
        call("POST", "/api/users", "{\"email\":\"login@example.org\",\"password\":\"password123\"}");
        assertEquals(401, call("POST", "/api/login",
                "{\"email\":\"login@example.org\",\"password\":\"wrong\"}").status());
        assertEquals(401, call("POST", "/api/login",
                "{\"email\":\"missing@example.org\",\"password\":\"password123\"}").status());
        assertEquals(400, call("POST", "/api/login", "{}").status());
    }

    @Test
    void telemetryForUnknownDeviceGives404() {
        assertEquals(404, call("POST", "/api/telemetry",
                "{\"deviceId\":\"" + UUID.randomUUID() + "\",\"time\":\"2026-11-06T12:00:00Z\",\"telemetryType\":1,\"value\":1}")
                .status());
    }

    // ---------- уведомления ----------

    @Test
    void deviceStatus() throws Exception {
        UUID id = existingDevice();
        ApiRouter.Response response = call("GET", "/api/notifications/devices/" + id + "/status", null);
        assertEquals(200, response.status());
        assertEquals(Map.of("deviceId", id.toString(), "state", DeviceState.ON.name()), json(response));
        assertEquals(List.of(id), notifications.statusRequests);
    }

    @Test
    void deviceStatusWithBadUuidGives400() {
        assertEquals(400, call("GET", "/api/notifications/devices/xyz/status", null).status());
        assertTrue(notifications.statusRequests.isEmpty());
    }

    @Test
    void statusOfMissingDeviceGives404WithoutEnqueue() {
        assertEquals(404, call("GET", "/api/notifications/devices/" + UUID.randomUUID() + "/status", null).status());
        assertTrue(notifications.statusRequests.isEmpty());
    }

    // ---------- непредвиденные ошибки ----------

    @Test
    void databaseErrorGives500WithoutDetails() throws Exception {
        FakeDeviceRepository broken = new FakeDeviceRepository() {
            @Override
            public Optional<DeviceEntity> findById(UUID id) {
                throw new DatabaseException("connection refused", null);
            }
        };
        ApiRouter.Response r = routerWith(broken).handle("GET", "/api/devices/" + UUID.randomUUID(), new byte[0]);
        assertEquals(500, r.status());
        assertFalse(json(r).get("error").toString().contains("connection refused"));
    }
}