package com.iotplatform.iotcore.service;

import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.repository.NotificationDeliveryRepository;
import com.iotplatform.iotcore.repository.NotificationDeliveryRepository.BufferEntry;

import java.time.Instant;
import java.util.UUID;

public final class NotificationDeliveryService {
    public enum Outcome { DELIVERED, BUFFERED, SKIPPED }
    public enum State { ACQUIRED, BUSY, COMPLETED }
    public record ClaimReply(State state, UUID claimToken, Instant leaseUntil) {}
    public static final class Conflict extends RuntimeException {}

    private final DatabaseUtils db;
    private final NotificationDeliveryRepository repository;

    public NotificationDeliveryService(DatabaseUtils db) {
        this.db = db;
        this.repository = new NotificationDeliveryRepository(db);
    }

    public ClaimReply claim(UUID event, String channel) {
        return db.transaction(() -> {
            UUID token = UUID.randomUUID();
            var lease = repository.acquire(event, channel, token);
            if (lease.isPresent()) return new ClaimReply(State.ACQUIRED, token, lease.get());
            var existing = repository.lock(event, channel).orElseThrow();
            return existing.outcome() == null
                    ? new ClaimReply(State.BUSY, null, existing.leaseUntil())
                    : new ClaimReply(State.COMPLETED, null, null);
        });
    }

    public void release(UUID event, String channel, UUID token) {
        if (!repository.release(event, channel, token)) throw new Conflict();
    }

    public void complete(UUID event, String channel, UUID token, Outcome outcome) {
        if (outcome == Outcome.BUFFERED) throw new IllegalArgumentException();
        finish(event, channel, token, outcome, null);
    }

    public void buffer(UUID event, String channel, UUID token, BufferEntry entry) {
        finish(event, channel, token, Outcome.BUFFERED, entry);
    }

    public void enqueueLegacy(String channel, BufferEntry entry) {
        repository.enqueue(null, channel, entry);
    }

    private void finish(UUID event, String channel, UUID token, Outcome outcome, BufferEntry entry) {
        db.transaction(() -> {
            var claim = repository.lock(event, channel).orElseThrow(Conflict::new);
            if (!claim.token().equals(token)) throw new Conflict();
            if (outcome.name().equals(claim.outcome())) return null;
            if (!claim.active() || claim.outcome() != null) throw new Conflict();
            if (entry != null) repository.enqueue(event, channel, entry);
            if (!repository.complete(event, channel, token, outcome.name())) throw new Conflict();
            return null;
        });
    }
}
