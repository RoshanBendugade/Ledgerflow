package com.roshan.ledgerflow;

import com.roshan.ledgerflow.outbox.OutboxRelay;
import com.roshan.ledgerflow.outbox.OutboxService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.junit.jupiter.api.BeforeEach;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;


import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "outbox.relay.enabled=false")
@Import(TestcontainersConfiguration.class)
class OutboxRelayIntegrationTest {

    @Autowired
    private OutboxService outboxService;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private KafkaTemplate<String, String> kafkaTemplate;

    @BeforeEach
    void cleanOutbox() {
        jdbcTemplate.update("DELETE FROM outbox_events");
    }


    private UUID createMerchant() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Relay Test Merchant",
                "relay-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    @Test
    void shouldPublishToPaymentsEventsKeyedByPaymentIdAndMarkPublished() {
        UUID merchantId = createMerchant();
        UUID paymentId = UUID.randomUUID();

        outboxService.enqueue(
                merchantId,
                "payment_intent",
                paymentId,
                "payment_intent.succeeded",
                Map.of(
                        "paymentIntentId", paymentId.toString(),
                        "merchantId", merchantId.toString(),
                        "amountMinor", 50000L,
                        "currency", "INR"
                )
        );

        @SuppressWarnings("unchecked")
        SendResult<String, String> ack = mock(SendResult.class);
        when(kafkaTemplate.send(eq("payments.events"), eq(paymentId.toString()), anyString()))
                .thenReturn(CompletableFuture.completedFuture(ack));

        int published = outboxRelay.publishBatch();
        assertEquals(1, published);

        verify(kafkaTemplate).send(eq("payments.events"), eq(paymentId.toString()), anyString());

        Integer remaining = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE merchant_id = ? AND published_at IS NULL",
                Integer.class,
                merchantId
        );
        assertEquals(0, remaining);
    }

    @Test
    void shouldRollbackAndLeaveUnpublishedWhenKafkaIsDown() {
        UUID merchantId = createMerchant();
        UUID paymentId = UUID.randomUUID();

        outboxService.enqueue(
                merchantId,
                "payment_intent",
                paymentId,
                "payment_intent.failed",
                Map.of(
                        "paymentIntentId", paymentId.toString(),
                        "merchantId", merchantId.toString(),
                        "amountMinor", 50000L,
                        "currency", "INR"
                )
        );

        CompletableFuture<SendResult<String, String>> failedFuture = new CompletableFuture<>();
        failedFuture.completeExceptionally(new RuntimeException("Kafka broker unavailable"));
        when(kafkaTemplate.send(eq("payments.events"), eq(paymentId.toString()), anyString()))
                .thenReturn(failedFuture);

        assertThrows(IllegalStateException.class, () -> outboxRelay.publishBatch());

        Integer stillUnpublished = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE merchant_id = ? AND published_at IS NULL",
                Integer.class,
                merchantId
        );
        assertEquals(1, stillUnpublished);
    }
}
