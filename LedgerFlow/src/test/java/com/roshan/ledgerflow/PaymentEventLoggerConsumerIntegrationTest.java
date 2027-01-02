package com.roshan.ledgerflow;

import com.roshan.ledgerflow.outbox.PaymentEventLoggerConsumer;
import com.roshan.ledgerflow.outbox.ProcessedEventRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PaymentEventLoggerConsumerIntegrationTest {

    @Autowired
    private PaymentEventLoggerConsumer consumer;

    @Autowired
    private ProcessedEventRepository processedEventRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    void shouldProcessEventOnceAndSkipDuplicateDelivery() {
        long eventId = System.nanoTime();
        String envelope = """
                {
                    "eventId": %d,
                    "eventType": "payment_intent.succeeded",
                    "aggregateType": "payment_intent",
                    "aggregateId": "%s",
                    "merchantId": "%s",
                    "payload": {"amountMinor": 50000, "currency": "INR"}
                }
                """.formatted(eventId, UUID.randomUUID(), UUID.randomUUID());

        assertTrue(consumer.handleMessage(envelope));
        assertFalse(consumer.handleMessage(envelope));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE consumer = ? AND event_id = ?",
                Integer.class,
                PaymentEventLoggerConsumer.CONSUMER_NAME,
                eventId
        );
        assertEquals(1, count);
    }

    @Test
    void shouldAllowDifferentConsumersToProcessSameEventIndependently() {
        long eventId = System.nanoTime() + 1;

        assertTrue(processedEventRepository.markIfUnprocessed("consumer-a", eventId));
        assertTrue(processedEventRepository.markIfUnprocessed("consumer-b", eventId));
        assertFalse(processedEventRepository.markIfUnprocessed("consumer-a", eventId));
    }
}
