package com.iotplatform.iotcore.http;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NotificationStatusIT extends OutboxRouterFixture {
    @Test
    void postAcceptsAndGetReturnsCurrentStateWithNotificationServiceOff() throws Exception {
        UUID device = seedDevice();
        String path = "/api/notifications/devices/" + device + "/status";
        ApiRouter.Response accepted = call("POST", path, null);
        assertEquals(202, accepted.status());
        assertNull(accepted.body());
        assertEquals(1, outboxCount());

        ApiRouter.Response legacy = call("GET", path, null);
        assertEquals(200, legacy.status());
        var body = Json.MAPPER.readTree(legacy.body());
        assertEquals(device.toString(), body.required("deviceId").asText());
        assertEquals("ON", body.required("state").asText());
        assertEquals(2, count("""
                SELECT count(*) FROM notification_outbox
                WHERE event_type='device-status-requested' AND envelope->'payload'->>'deviceId'=?
                """, device.toString()));
        assertEquals(2, count("SELECT count(DISTINCT event_id) FROM notification_outbox"));
    }

    @Test
    void outboxAgeMigrationPreservesLegacyUnknownAge() {
        db.update("ALTER TABLE notification_outbox DROP COLUMN created_at");
        outbox.enqueue("user-registered", java.util.Map.of());
        db.initSchema();
        db.initSchema();
        assertEquals(1, count("SELECT count(*) FROM notification_outbox WHERE created_at IS NULL"));

        outbox.enqueue("user-registered", java.util.Map.of());
        assertEquals(1, count("SELECT count(*) FROM notification_outbox WHERE created_at IS NULL"));
        assertEquals(1, count("SELECT count(*) FROM notification_outbox WHERE created_at IS NOT NULL"));
    }

    @Test
    void missingDeviceAndFailedCommitNeverAcceptOrStoreAnEvent() {
        String missing = "/api/notifications/devices/" + UUID.randomUUID() + "/status";
        assertEquals(404, call("POST", missing, null).status());
        assertEquals(404, call("GET", missing, null).status());
        assertEquals(0, outboxCount());

        UUID device = seedDevice();
        db.update("""
                CREATE FUNCTION reject_status_commit() RETURNS trigger LANGUAGE plpgsql AS
                $$ BEGIN RAISE EXCEPTION 'status commit rejected'; END; $$
                """);
        db.update("""
                CREATE CONSTRAINT TRIGGER reject_status_commit AFTER INSERT ON notification_outbox
                DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reject_status_commit()
                """);
        String path = "/api/notifications/devices/" + device + "/status";
        assertEquals(500, call("POST", path, null).status());
        assertEquals(500, call("GET", path, null).status());
        assertEquals(0, outboxCount());
    }
}
