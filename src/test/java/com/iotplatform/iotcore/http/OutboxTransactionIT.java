package com.iotplatform.iotcore.http;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

class OutboxTransactionIT extends OutboxRouterFixture {
    @Test
    void tx01UserRegistrationRollsBack() {
        rejectOutboxInsert("user-registered");
        assertEquals(500, call("POST", "/api/users", userBody()).status());
        assertEquals(0, count("SELECT count(*) FROM users"));
        assertEquals(0, outboxCount());
        assertRejectedInsertAttempts(1);
    }

    @Test
    void tx02DeviceInsertAndUpdateRollBack() {
        UUID existing = seedDevice();
        UUID fresh = UUID.randomUUID();
        rejectOutboxInsert("device-registered");

        assertEquals(500, call("POST", "/api/devices", deviceBody(fresh, 45)).status());
        assertEquals(500, call("POST", "/api/devices", deviceBody(existing, 45)).status());
        assertEquals(1, count("SELECT count(*) FROM device"));
        assertEquals(new Battery(60, true), battery(existing));
        assertEquals("Initial device", db.query("SELECT name FROM device WHERE id=?",
                row -> row.getString(1), existing).getFirst());
        assertEquals(0, outboxCount());
        assertRejectedInsertAttempts(2);
    }

    @Test
    void tx03ChargeAndFlagRollBack() {
        UUID device = seedDevice();
        rejectOutboxInsert("battery-low");

        assertEquals(500, updateBattery(device, 10));
        assertEquals(new Battery(60, true), battery(device));
        assertEquals(0, outboxCount());
        assertRejectedInsertAttempts(1);
    }

    @Test
    void tx04TelemetryAndLatestTimestampRollBack() {
        UUID device = seedDevice();
        OffsetDateTime before = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        db.update("UPDATE device SET last_trans=? WHERE id=?", before, device);
        seedNonStrictRule(device);
        rejectOutboxInsert("telemetry-alert");

        assertEquals(500, call("POST", "/api/telemetry", telemetryBody(device)).status());
        assertEquals(0, count("SELECT count(*) FROM telemetry WHERE device_id=?", device));
        assertEquals(before.toInstant(), db.query("SELECT last_trans FROM device WHERE id=?",
                row -> row.getObject(1, OffsetDateTime.class).toInstant(), device).getFirst());
        assertEquals(0, outboxCount());
        assertRejectedInsertAttempts(1);
    }

    @Test
    void tx05ConcurrentLowReportsShareOneTransitionUntilRearmed() throws Exception {
        UUID device = seedDevice();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Callable<Integer> report = () -> {
                ready.countDown();
                assertTrue(start.await(5, TimeUnit.SECONDS));
                return updateBattery(device, 10);
            };
            var first = pool.submit(report);
            var second = pool.submit(report);
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            assertEquals(200, first.get(10, TimeUnit.SECONDS));
            assertEquals(200, second.get(10, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(new Battery(10, false), battery(device));
        assertEquals(1, count("SELECT count(*) FROM notification_outbox WHERE event_type='battery-low'"));
        assertEquals(200, updateBattery(device, 60));
        assertEquals(new Battery(60, true), battery(device));
        assertEquals(200, updateBattery(device, 10));
        assertEquals(2, outboxCount());
        assertEquals(2, count("SELECT count(DISTINCT event_id) FROM notification_outbox WHERE event_type='battery-low'"));
        assertEquals(new Battery(10, false), battery(device));
    }

    private void assertRejectedInsertAttempts(long expected) {
        // PostgreSQL identity allocations survive rollback, so a failure before INSERT cannot pass.
        assertEquals(expected, count("SELECT CASE WHEN is_called THEN last_value ELSE 0 END "
                + "FROM notification_outbox_id_seq"));
    }

    private void rejectOutboxInsert(String eventType) {
        // Constants from the test cases above. PostgreSQL rejects the actual production INSERT.
        db.update("ALTER TABLE notification_outbox ADD CHECK (event_type <> '" + eventType + "')");
    }

    private record Battery(int charge, boolean armed) {}

    private Battery battery(UUID id) {
        return db.query("SELECT charge_level, battery_notify_allowed FROM device WHERE id=?",
                row -> new Battery(row.getInt(1), row.getBoolean(2)), id).getFirst();
    }

}
