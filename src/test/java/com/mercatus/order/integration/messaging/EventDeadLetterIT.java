package com.mercatus.order.integration.messaging;

import com.mercatus.order.infrastructure.messaging.contract.ContractViolationException;
import com.mercatus.order.support.KafkaProbe;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@Testcontainers
@SpringBootTest(properties = "spring.datasource.hikari.connection-init-sql=SET lock_timeout = '1s'")
@DirtiesContext
class EventDeadLetterIT {

    private static final String EVENTS = "inventory.events.v1";
    private static final String DEAD_LETTERS = "inventory.events.v1-dlt";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:17");

    @Container
    @ServiceConnection
    static KafkaContainer kafka = new KafkaContainer("apache/kafka:3.9.1");

    @Autowired
    JdbcTemplate jdbc;

    private KafkaProbe deadLetters;

    @BeforeAll
    static void createTopics() {
        KafkaProbe.createTopics(kafka.getBootstrapServers(), "inventory.commands.v1", EVENTS, DEAD_LETTERS);
    }

    @BeforeEach
    void setUp() {
        deadLetters = new KafkaProbe(kafka.getBootstrapServers(), DEAD_LETTERS);
    }

    @AfterEach
    void tearDown() {
        deadLetters.close();
    }

    @Test
    void contractViolationGoesStraightToTheDeadLetterTopicAndTheNextMessageIsProcessed() {
        String key = UUID.randomUUID().toString();
        UUID next = UUID.randomUUID();

        long sentAt = System.nanoTime();
        KafkaProbe.send(kafka.getBootstrapServers(), EVENTS, key, "{ not json");
        send(next, UUID.randomUUID());

        var deadLetter = awaitDeadLetter(key);
        assertThat(secondsSince(sentAt)).isLessThan(2.0);
        assertThat(deadLetter.value()).isEqualTo("{ not json");
        assertThat(header(deadLetter, KafkaHeaders.DLT_ORIGINAL_TOPIC)).isEqualTo(EVENTS);
        assertThat(header(deadLetter, KafkaHeaders.DLT_ORIGINAL_OFFSET)).isNotNull();
        assertThat(header(deadLetter, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN))
                .isEqualTo(ContractViolationException.class.getName());
        awaitProcessed(next);
        await().atMost(Duration.ofSeconds(10)).until(() ->
                KafkaProbe.groupCaughtUp(kafka.getBootstrapServers(), "order-service", EVENTS));
    }

    @Test
    void defectIsTriedThreeTimesThenGoesToTheDeadLetterTopicAndTheNextMessageIsProcessed() {
        UUID orderId = UUID.randomUUID();
        UUID failing = UUID.randomUUID();
        UUID next = UUID.randomUUID();

        jdbc.execute("ALTER TABLE inbox_message ADD CONSTRAINT dead_letter_probe CHECK (message_id <> '"
                + failing + "')");
        try {
            long sentAt = System.nanoTime();
            String failingEvent = send(failing, orderId);
            send(next, UUID.randomUUID());

            var deadLetter = awaitDeadLetter(orderId.toString());
            assertThat(secondsSince(sentAt)).isBetween(3.0, 10.0);
            assertThat(deadLetter.value()).isEqualTo(failingEvent);
            assertThat(header(deadLetter, KafkaHeaders.DLT_EXCEPTION_MESSAGE)).contains("dead_letter_probe");
            awaitProcessed(next);
            assertThat(processed(failing)).isFalse();
        } finally {
            jdbc.execute("ALTER TABLE inbox_message DROP CONSTRAINT dead_letter_probe");
        }
    }

    @Test
    void unavailableDatabaseKeepsTheMessageUntilItRecovers() throws Exception {
        UUID orderId = UUID.randomUUID();
        UUID messageId = UUID.randomUUID();

        try (Connection lock = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword())) {
            lock.setAutoCommit(false);
            lock.createStatement().execute("LOCK TABLE inbox_message IN ACCESS EXCLUSIVE MODE");

            send(messageId, orderId);

            await().during(Duration.ofSeconds(6)).atMost(Duration.ofSeconds(8))
                    .until(() -> deadLetters(orderId.toString()) == 0);
            lock.rollback();
        }

        awaitProcessed(messageId);
        assertThat(deadLetters(orderId.toString())).isZero();
    }

    private String send(UUID messageId, UUID orderId) {
        String event = """
                {
                  "messageId": "%s",
                  "type": "inventory.ReservationReleased",
                  "schemaVersion": 1,
                  "occurredAt": "2026-12-03T20:00:00Z",
                  "aggregateId": "%s",
                  "correlationId": "corr-%s",
                  "causationId": null,
                  "payload": { "orderId": "%s", "reservationId": "%s" }
                }
                """.formatted(messageId, orderId, orderId, orderId, UUID.randomUUID());
        KafkaProbe.send(kafka.getBootstrapServers(), EVENTS, orderId.toString(), event);
        return event;
    }

    private void awaitProcessed(UUID messageId) {
        await().atMost(Duration.ofSeconds(30)).until(() -> processed(messageId));
    }

    private boolean processed(UUID messageId) {
        return jdbc.queryForObject("SELECT count(*) FROM inbox_message WHERE message_id = ?", Long.class,
                messageId) == 1;
    }

    private ConsumerRecord<String, String> awaitDeadLetter(String key) {
        var found = deadLetters.await(record -> key.equals(record.key()), 1, Duration.ofSeconds(30));
        assertThat(found).as("dead letter with key %s", key).hasSize(1);
        return found.getFirst();
    }

    private long deadLetters(String key) {
        return deadLetters.await(record -> key.equals(record.key()), Integer.MAX_VALUE, Duration.ofMillis(300))
                .size();
    }

    private String header(ConsumerRecord<String, String> record, String name) {
        var header = record.headers().lastHeader(name);
        assertThat(header).as("header %s", name).isNotNull();
        return new String(header.value(), StandardCharsets.UTF_8);
    }

    private double secondsSince(long nanoTime) {
        return (System.nanoTime() - nanoTime) / 1_000_000_000.0;
    }
}
