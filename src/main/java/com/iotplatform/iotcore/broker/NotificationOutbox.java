package com.iotplatform.iotcore.broker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.iotplatform.iotcore.db.DatabaseUtils;
import com.iotplatform.iotcore.http.Json;

import java.util.Map;
import java.util.UUID;

public final class NotificationOutbox implements AutoCloseable {
    private final OutboxRepository repository;
    private final OutboxWorker worker;

    public NotificationOutbox(DatabaseUtils database, String brokerUri) {
        repository = new OutboxRepository(database);
        worker = new OutboxWorker(database, repository, new RabbitMqPublisher(brokerUri));
    }

    public void enqueue(String type, Object payload) {
        UUID eventId = UUID.randomUUID();
        try {
            String envelope = Json.MAPPER.writeValueAsString(Map.of(
                    "version", 1, "eventId", eventId, "type", type, "payload", payload));
            repository.insert(eventId, type, envelope);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Не удалось сериализовать событие " + type, e);
        }
    }

    public void start() {
        worker.start();
    }

    @Override
    public void close() {
        worker.close();
    }
}
