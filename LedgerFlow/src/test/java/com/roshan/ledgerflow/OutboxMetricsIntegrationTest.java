package com.roshan.ledgerflow;

import com.roshan.ledgerflow.outbox.OutboxMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class OutboxMetricsIntegrationTest {

    @Autowired
    private OutboxMetrics outboxMetrics;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanOutbox() {
        jdbcTemplate.update("DELETE FROM outbox_events");
    }

    @Test
    void shouldExposeZeroWhenOutboxIsEmpty() {
        outboxMetrics.refresh();

        double count = meterRegistry.get("outbox.unpublished.count").gauge().value();
        double age = meterRegistry.get("outbox.unpublished.oldest.age.seconds").gauge().value();

        assertEquals(0.0, count);
        assertEquals(0.0, age);
    }

    @Test
    void shouldExposeUnpublishedCountAndOldestAgeSeconds() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Metrics Merchant",
                "metrics-" + merchantId + "@example.com"
        );

        // Insert one row aged 120s and one fresh row.
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (merchant_id, aggregate_type, aggregate_id, event_type, payload, created_at)
                VALUES (?, 'payment_intent', ?, 'payment_intent.succeeded', '{}'::jsonb, ?)
                """,
                merchantId,
                UUID.randomUUID(),
                OffsetDateTime.now().minusSeconds(120)
        );
        jdbcTemplate.update(
                """
                INSERT INTO outbox_events (merchant_id, aggregate_type, aggregate_id, event_type, payload)
                VALUES (?, 'payment_intent', ?, 'payment_intent.succeeded', '{}'::jsonb)
                """,
                merchantId,
                UUID.randomUUID()
        );

        outboxMetrics.refresh();

        double count = meterRegistry.get("outbox.unpublished.count").gauge().value();
        double age = meterRegistry.get("outbox.unpublished.oldest.age.seconds").gauge().value();

        assertEquals(2.0, count);
        assertTrue(age >= 115.0, "Expected oldest age >= 115s, got " + age);
    }
}
