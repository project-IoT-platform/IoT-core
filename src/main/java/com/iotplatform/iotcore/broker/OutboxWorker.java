package com.iotplatform.iotcore.broker;

import com.iotplatform.iotcore.db.DatabaseUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class OutboxWorker implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OutboxWorker.class);
    private static final int BATCH_SIZE = 32;
    private static final long POLL_SECONDS = 1;
    private static final long MAX_BACKOFF_SECONDS = 30;
    private static final long WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final DatabaseUtils database;
    private final OutboxRepository repository;
    private final RabbitMqPublisher publisher;
    private final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("notification-outbox-worker").factory());

    private boolean started;
    private volatile boolean closed;
    private long backoffSeconds;
    private long lastWarningNanos;
    private boolean warningLogged;
    private OutboxRepository.Event currentEvent;

    OutboxWorker(DatabaseUtils database, OutboxRepository repository, RabbitMqPublisher publisher) {
        this.database = database;
        this.repository = repository;
        this.publisher = publisher;
    }

    synchronized void start() {
        if (started || closed) return;
        started = true;
        schedule(0);
    }

    private void schedule(long delaySeconds) {
        if (closed) return;
        try {
            executor.schedule(() -> schedule(drain()), delaySeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            if (stop()) {
                log.error("Планировщик Outbox отклонил запуск. Worker остановлен.", e);
                publisher.close();
            }
        }
    }

    private long drain() {
        try {
            for (int i = 0; i < BATCH_SIZE && !closed && !Thread.currentThread().isInterrupted(); i++) {
                boolean published = database.transaction(this::publishNext);
                recordSuccess();
                if (!published) break;
            }
            return POLL_SECONDS;
        } catch (RuntimeException e) {
            if (closed) return POLL_SECONDS;
            return recordFailure(e);
        } finally {
            currentEvent = null;
        }
    }

    private boolean publishNext() {
        currentEvent = repository.lockNext();
        if (currentEvent == null) return false;
        publisher.publish(currentEvent);
        repository.delete(currentEvent.id());
        return true;
    }

    private void recordSuccess() {
        if (backoffSeconds != 0) {
            log.info("Работа Outbox восстановлена");
            backoffSeconds = 0;
        }
    }

    private long recordFailure(RuntimeException failure) {
        long now = System.nanoTime();
        boolean first = backoffSeconds == 0;
        backoffSeconds = first ? POLL_SECONDS : Math.min(MAX_BACKOFF_SECONDS, backoffSeconds * 2);
        String reason = failure instanceof RabbitMqPublisher.PublishFailure
                ? failure.getMessage() : "Ошибка транзакции Outbox";
        Object eventId = currentEvent == null ? null : currentEvent.eventId();
        String type = currentEvent == null ? null : safeType(currentEvent.type());
        String message = "Публикация Outbox отложена на {} с, eventId={}, type={}, причина={}";
        if (!warningLogged || now - lastWarningNanos >= WARN_INTERVAL_NANOS) {
            warningLogged = true;
            lastWarningNanos = now;
            if (first) {
                log.warn(message, backoffSeconds, eventId, type, reason, sanitizedTrace(failure));
            } else {
                log.warn(message, backoffSeconds, eventId, type, reason);
            }
        } else {
            log.debug(message, backoffSeconds, eventId, type, reason);
        }
        return backoffSeconds;
    }

    private static String safeType(String type) {
        return switch (type) {
            case "device-pending", "user-registered", "device-registered", "battery-low", "telemetry-alert",
                    "device-status-requested", "password-reset-requested" -> type;
            default -> "неизвестный тип";
        };
    }

    static Throwable sanitizedTrace(Throwable failure) {
        // SQL errors and broker replies can contain message contents or credentials.
        Throwable origin = failure.getCause() == null ? failure : failure.getCause();
        var trace = new IllegalStateException(origin.getClass().getSimpleName());
        trace.setStackTrace(origin.getStackTrace());
        return trace;
    }

    private synchronized boolean stop() {
        if (closed) return false;
        closed = true;
        executor.shutdownNow();
        return true;
    }

    @Override
    public void close() {
        boolean interrupted = Thread.currentThread().isInterrupted();
        try {
            stop();
            publisher.close();
            if (!executor.awaitTermination(6, TimeUnit.SECONDS)) {
                log.warn("Worker Outbox не завершился за 6 с");
            }
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
