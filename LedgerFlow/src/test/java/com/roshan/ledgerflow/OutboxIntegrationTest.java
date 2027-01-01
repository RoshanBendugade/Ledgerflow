package com.roshan.ledgerflow;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.psp.PspCallbackRequest;
import com.roshan.ledgerflow.psp.PspCallbackService;
import com.roshan.ledgerflow.psp.PspOutcome;
import com.roshan.ledgerflow.refund.RefundService;
import com.roshan.ledgerflow.refund.RefundValidationException;
import com.roshan.ledgerflow.refund.dto.CreateRefundRequest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(properties = "psp.dispatch.enabled=false")
@Import(TestcontainersConfiguration.class)
class OutboxIntegrationTest {

    @Autowired
    private PspCallbackService pspCallbackService;

    @Autowired
    private RefundService refundService;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private UUID createMerchant() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Outbox Merchant",
                "outbox-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private PaymentIntent createProcessingPayment(UUID merchantId, long amountPaise) {
        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Outbox test",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        return paymentIntentRepository.saveAndFlush(payment);
    }

    @Test
    void shouldWritePaymentSucceededOutboxRowOnce() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);

        PspCallbackRequest callback = new PspCallbackRequest(
                payment.getId(),
                "psp_outbox_" + UUID.randomUUID(),
                PspOutcome.AUTHORIZED,
                null
        );

        pspCallbackService.handleCallback(callback);
        // Duplicate callback must not write a second outbox row.
        pspCallbackService.handleCallback(callback);

        var rows = jdbcTemplate.queryForList(
                """
                SELECT event_type, aggregate_type, aggregate_id, payload::text AS payload, published_at
                  FROM outbox_events
                 WHERE merchant_id = ?
                """,
                merchantId
        );
        assertEquals(1, rows.size());

        var row = rows.get(0);
        assertEquals("payment_intent.succeeded", row.get("event_type"));
        assertEquals("payment_intent", row.get("aggregate_type"));
        assertEquals(payment.getId(), row.get("aggregate_id"));
        assertNull(row.get("published_at"));

        JsonNode payload = objectMapper.readTree((String) row.get("payload"));
        assertEquals(payment.getId().toString(), payload.get("paymentIntentId").asString());
        assertEquals(merchantId.toString(), payload.get("merchantId").asString());
        assertEquals(50000L, payload.get("amountMinor").asLong());
        assertEquals("INR", payload.get("currency").asString());
        assertNotNull(payload.get("occurredAt").asString());
    }

    @Test
    void shouldWritePaymentFailedOutboxRow() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);

        pspCallbackService.handleCallback(new PspCallbackRequest(
                payment.getId(),
                "psp_fail_" + UUID.randomUUID(),
                PspOutcome.TIMEOUT,
                "psp_timeout"
        ));

        var rows = jdbcTemplate.queryForList(
                "SELECT event_type, payload::text AS payload FROM outbox_events WHERE merchant_id = ?",
                merchantId
        );
        assertEquals(1, rows.size());
        assertEquals("payment_intent.failed", rows.get(0).get("event_type"));
        JsonNode payload = objectMapper.readTree((String) rows.get(0).get("payload"));
        assertEquals("psp_timeout", payload.get("failureCode").asString());
    }

    @Test
    void shouldWriteRefundSucceededOutboxRow() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);
        payment.markSucceeded();
        payment = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(payment);

        refundService.createRefund(
                merchantId,
                new CreateRefundRequest(payment.getId(), 10000L, "outbox_refund_test")
        );

        var rows = jdbcTemplate.queryForList(
                "SELECT event_type, aggregate_type, payload::text AS payload FROM outbox_events WHERE merchant_id = ?",
                merchantId
        );
        assertEquals(1, rows.size());
        assertEquals("refund.succeeded", rows.get(0).get("event_type"));
        assertEquals("refund", rows.get(0).get("aggregate_type"));

        JsonNode payload = objectMapper.readTree((String) rows.get(0).get("payload"));
        assertEquals(payment.getId().toString(), payload.get("paymentIntentId").asString());
        assertEquals(10000L, payload.get("amountMinor").asLong());
        assertEquals("INR", payload.get("currency").asString());
        assertNotNull(payload.get("occurredAt").asString());
    }

    @Test
    void shouldLeaveNoOutboxRowWhenLedgerPostingRollsBack() {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createProcessingPayment(merchantId, 50000);
        payment.markSucceeded();
        payment = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(payment);

        final UUID paymentId = payment.getId();
        // MERCHANT_AVAILABLE is only 49000 after 2% fee, so refunding 50000 rolls back.
        assertThrows(
                RefundValidationException.class,
                () -> refundService.createRefund(
                        merchantId,
                        new CreateRefundRequest(paymentId, 50000L, "should_rollback")
                )
        );

        Integer outboxCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE merchant_id = ? AND event_type = 'refund.succeeded'",
                Integer.class,
                merchantId
        );
        assertEquals(0, outboxCount);
    }
}
