package com.iotplatform.iotcore.broker;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;
import com.rabbitmq.client.impl.DefaultExceptionHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

final class RabbitMqPublisher implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RabbitMqPublisher.class);
    private static final String EXCHANGE = "iot.events";
    private static final String QUEUE = "notification.events";
    private static final String DEAD_LETTER_QUEUE = QUEUE + ".dlq";
    private static final int CONFIRM_TIMEOUT_MS = 5000;
    private static final int ABORT_TIMEOUT_MS = 1000;
    private static final int RELEASE_TIMEOUT_MS = 2500;

    static final class PublishFailure extends RuntimeException {
        PublishFailure(String reason, Throwable cause) {
            super(reason, cause);
        }
    }

    private static final class Session {
        private final AtomicReference<String> returned = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);
        private boolean releasing;
        private Socket socket;
        private Connection connection;
        private Channel channel;
    }

    private final ConnectionFactory factory = new ConnectionFactory();
    private Session session;
    private boolean closed;

    RabbitMqPublisher(String brokerUri) {
        try {
            factory.setUri(brokerUri);
        } catch (Exception e) {
            throw new IllegalArgumentException("Некорректный RABBITMQ_URI: " + e.getClass().getSimpleName());
        }
        factory.setAutomaticRecoveryEnabled(false);
        factory.setConnectionTimeout(3000);
        factory.setHandshakeTimeout(5000);
        factory.setChannelRpcTimeout(5000);
        factory.setSocketConfigurator(factory.getSocketConfigurator().andThen(this::attachSocket));
        factory.setExceptionHandler(new DefaultExceptionHandler() {
            @Override
            public void handleUnexpectedConnectionDriverException(Connection connection, Throwable failure) {
                if (isExpectedDisconnect(failure)) {
                    log.debug("Сетевой сбой драйвера RabbitMQ: {}", failure.getClass().getSimpleName());
                } else {
                    super.handleUnexpectedConnectionDriverException(connection, OutboxWorker.sanitizedTrace(failure));
                }
            }
        });
    }

    private static boolean isExpectedDisconnect(Throwable failure) {
        if (failure instanceof ConnectException || failure instanceof SocketTimeoutException) return true;
        if (!(failure instanceof SocketException) || failure.getMessage() == null) return false;
        return switch (failure.getMessage()) {
            case "Connection reset", "Connection reset by peer", "Socket closed", "Broken pipe" -> true;
            default -> false;
        };
    }

    void publish(OutboxRepository.Event event) {
        String routingKey = "notification." + event.type();
        if (routingKey.getBytes(StandardCharsets.UTF_8).length > 255) {
            throw new PublishFailure("Outbox заблокирован: routing key записи превышает лимит AMQP", null);
        }

        try {
            Session active = connect();
            String messageId = event.eventId().toString();
            active.returned.set(null);
            var properties = new AMQP.BasicProperties.Builder()
                    .contentType("application/json")
                    .deliveryMode(2)
                    .messageId(messageId)
                    .build();
            active.channel.basicPublish(EXCHANGE, routingKey, true,
                    properties, event.json().getBytes(StandardCharsets.UTF_8));
            // RabbitMQ emits basic.return before the confirm for a mandatory unroutable publish.
            if (!active.channel.waitForConfirms(CONFIRM_TIMEOUT_MS)) {
                throw new PublishFailure("RabbitMQ отклонил публикацию (NACK)", null);
            }
            String returned = active.returned.get();
            if (returned != null) {
                String reason = messageId.equals(returned)
                        ? "RabbitMQ не смог маршрутизировать событие"
                        : "RabbitMQ вернул сообщение с неожиданным messageId";
                throw new PublishFailure(reason, null);
            }
        } catch (InterruptedException e) {
            try {
                disconnect();
            } finally {
                Thread.currentThread().interrupt();
            }
            throw new PublishFailure("Публикация прервана", e);
        } catch (TimeoutException e) {
            disconnect();
            throw new PublishFailure("Таймаут RabbitMQ при подключении или подтверждении публикации", e);
        } catch (IOException | ShutdownSignalException e) {
            disconnect();
            throw new PublishFailure("Ошибка соединения или подтверждения RabbitMQ", e);
        } catch (PublishFailure e) {
            disconnect();
            throw e;
        } catch (RuntimeException e) {
            disconnect();
            throw new PublishFailure("Ошибка клиента RabbitMQ", e);
        }
    }

    private Session connect() throws IOException, TimeoutException, InterruptedException {
        Session existing;
        synchronized (this) {
            if (closed) throw new InterruptedException("Издатель остановлен");
            existing = session;
        }
        if (existing != null && existing.channel.isOpen()) return existing;

        disconnect();
        var candidate = new Session();
        if (!attach(candidate)) throw new InterruptedException("Издатель остановлен");
        Connection connection = factory.newConnection("iot-core-outbox");
        if (!attachConnection(candidate, connection)) {
            connection.abort(ABORT_TIMEOUT_MS);
            throw new InterruptedException("Издатель остановлен");
        }

        Channel channel = connection.createChannel();
        if (channel == null) throw new IOException("Не удалось открыть канал RabbitMQ");
        if (!attachChannel(candidate, channel)) throw new InterruptedException("Издатель остановлен");
        channel.exchangeDeclare(EXCHANGE, "topic", true);
        channel.queueDeclare(DEAD_LETTER_QUEUE, true, false, false, null);
        channel.queueDeclare(QUEUE, true, false, false,
                Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", DEAD_LETTER_QUEUE));
        channel.queueBind(QUEUE, EXCHANGE, "notification.*");
        channel.addReturnListener(message -> {
            String id = message.getProperties().getMessageId();
            candidate.returned.set(id == null ? "" : id);
        });
        channel.confirmSelect();
        return candidate;
    }

    private synchronized boolean attach(Session candidate) {
        if (closed) return false;
        session = candidate;
        return true;
    }

    private synchronized void attachSocket(Socket socket) throws SocketException {
        if (session == null || session.releasing) throw new SocketException("Socket closed");
        session.socket = socket;
    }

    private synchronized boolean attachConnection(Session candidate, Connection connection) {
        if (session != candidate || candidate.releasing) return false;
        candidate.connection = connection;
        return true;
    }

    private synchronized boolean attachChannel(Session candidate, Channel channel) {
        if (session != candidate || candidate.releasing) return false;
        candidate.channel = channel;
        return true;
    }

    private void disconnect() {
        release(false);
    }

    @Override
    public void close() {
        release(true);
    }

    private void release(boolean closing) {
        Session previous;
        boolean owner;
        synchronized (this) {
            if (closing) closed = true;
            previous = session;
            if (previous == null) return;
            owner = !previous.releasing;
            previous.releasing = true;
        }
        if (!owner) {
            awaitShutdown(previous.released, "сессия", deadlineAfter(ABORT_TIMEOUT_MS + RELEASE_TIMEOUT_MS));
            return;
        }
        try {
            abort(previous);
        } finally {
            synchronized (this) {
                session = null;
                previous.released.countDown();
            }
        }
    }

    private static void abort(Session previous) {
        Connection connection = previous.connection;
        Channel channel = previous.channel;
        var channelShutdown = new CountDownLatch(channel == null ? 0 : 1);
        var connectionShutdown = new CountDownLatch(connection == null ? 0 : 1);
        if (channel != null) channel.addShutdownListener(signal -> channelShutdown.countDown());
        if (connection != null) connection.addShutdownListener(signal -> connectionShutdown.countDown());
        try {
            // Closing TCP first interrupts blocked reads or writes before AMQP sends a close frame.
            if (previous.socket != null) previous.socket.close();
        } catch (IOException e) {
            log.warn("Не удалось закрыть сокет RabbitMQ: {}", e.getClass().getSimpleName());
        } finally {
            if (connection != null) connection.abort(ABORT_TIMEOUT_MS);
        }
        long deadline = deadlineAfter(RELEASE_TIMEOUT_MS);
        awaitShutdown(channelShutdown, "канал", deadline);
        awaitShutdown(connectionShutdown, "соединение", deadline);
    }

    private static long deadlineAfter(int timeoutMillis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    }

    private static void awaitShutdown(CountDownLatch shutdown, String resource, long deadline) {
        boolean interrupted = false;
        try {
            while (shutdown.getCount() != 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    log.warn("Таймаут освобождения ресурсов RabbitMQ: {}", resource);
                    return;
                }
                try {
                    if (shutdown.await(remaining, TimeUnit.NANOSECONDS)) return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
