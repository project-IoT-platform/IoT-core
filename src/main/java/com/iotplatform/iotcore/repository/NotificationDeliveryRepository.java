package com.iotplatform.iotcore.repository;

import com.iotplatform.iotcore.db.DatabaseUtils;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

/** SQL for delivery claims and the shared legacy/event buffer write. */
public final class NotificationDeliveryRepository {
    public record Claim(UUID token, Instant leaseUntil, String outcome, boolean active) {}

    public record BufferEntry(UUID userId, String type, UUID deviceId, String deviceName,
                              Instant time, String description, String details, String telegramText) {}

    private final DatabaseUtils db;

    public NotificationDeliveryRepository(DatabaseUtils db) {
        this.db = db;
    }

    public Optional<Instant> acquire(UUID event, String channel, UUID token) {
        return db.query("""
                INSERT INTO notification_event_delivery AS delivery
                    (event_id, channel, status, claim_token, lease_until)
                VALUES (?, ?, 'PROCESSING', ?, clock_timestamp() + interval '120 seconds')
                ON CONFLICT (event_id, channel) DO UPDATE
                SET claim_token=EXCLUDED.claim_token,
                    lease_until=clock_timestamp() + interval '120 seconds',
                    updated_at=clock_timestamp()
                WHERE delivery.status='PROCESSING' AND delivery.lease_until <= clock_timestamp()
                RETURNING lease_until
                """, row -> row.getObject(1, OffsetDateTime.class).toInstant(), event, channel, token)
                .stream().findFirst();
    }

    public Optional<Claim> lock(UUID event, String channel) {
        return db.query("""
                SELECT claim_token, lease_until, outcome, lease_until > clock_timestamp() AS active
                FROM notification_event_delivery WHERE event_id=? AND channel=? FOR UPDATE
                """, row -> {
            var until = row.getObject("lease_until", OffsetDateTime.class);
            return new Claim(row.getObject("claim_token", UUID.class),
                    until == null ? null : until.toInstant(), row.getString("outcome"), row.getBoolean("active"));
        }, event, channel).stream().findFirst();
    }

    public boolean complete(UUID event, String channel, UUID token, String outcome) {
        return db.update("""
                UPDATE notification_event_delivery
                SET status='COMPLETED', outcome=?, lease_until=NULL, updated_at=clock_timestamp()
                WHERE event_id=? AND channel=? AND claim_token=? AND status='PROCESSING'
                  AND lease_until > clock_timestamp()
                """, outcome, event, channel, token) == 1;
    }

    public boolean release(UUID event, String channel, UUID token) {
        return db.update("""
                DELETE FROM notification_event_delivery
                WHERE event_id=? AND channel=? AND claim_token=? AND status='PROCESSING'
                  AND lease_until > clock_timestamp()
                """, event, channel, token) == 1;
    }

    public void enqueue(UUID event, String channel, BufferEntry entry) {
        db.update("""
                INSERT INTO notification_buffer
                    (event_id,user_id,channel,type,device_id,device_name,event_time,description,details,telegram_text)
                VALUES (?,?,?,?,?,?,?,?,?,?)
                """, event, entry.userId(), channel, entry.type(), entry.deviceId(), entry.deviceName(),
                entry.time(), entry.description(), entry.details(), entry.telegramText());
    }
}
