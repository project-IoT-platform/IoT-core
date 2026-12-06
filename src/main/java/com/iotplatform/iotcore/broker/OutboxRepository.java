package com.iotplatform.iotcore.broker;

import com.iotplatform.iotcore.db.DatabaseUtils;

import java.util.UUID;

final class OutboxRepository {
    record Event(long id, UUID eventId, String type, String json) {}

    private final DatabaseUtils database;

    OutboxRepository(DatabaseUtils database) {
        this.database = database;
    }

    void insert(UUID eventId, String type, String envelope) {
        database.update("INSERT INTO notification_outbox(event_id, event_type, envelope) VALUES (?, ?, ?::jsonb)",
                eventId, type, envelope);
    }

    Event lockNext() {
        return database.query("""
                SELECT id, event_id, event_type, envelope FROM notification_outbox
                ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
                """, row -> new Event(row.getLong(1), row.getObject(2, UUID.class),
                row.getString(3), row.getString(4))).stream().findFirst().orElse(null);
    }

    void delete(long id) {
        database.update("DELETE FROM notification_outbox WHERE id = ?", id);
    }
}
