package com.roshan.ledgerflow;

import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.psp.PaymentConfirmedEvent;
import com.roshan.ledgerflow.psp.PspDispatcher;
import com.roshan.ledgerflow.psp.PspSimulator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest(properties = "psp.dispatch.enabled=true")
@Import(TestcontainersConfiguration.class)
class PspDispatcherFailureIntegrationTest {

    @Autowired
    private PspDispatcher pspDispatcher;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PspSimulator pspSimulator;

    @Test
    void shouldLeavePaymentVisiblyStuckInProcessingWhenDispatcherFails() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Stuck Payment Merchant",
                "stuck-" + merchantId + "@example.com"
        );

        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Dispatcher failure test",
                null
        );

        payment.transitionTo(PaymentStatus.PROCESSING);
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(payment);

        when(pspSimulator.simulate(any()))
                .thenThrow(new RuntimeException("Simulated PSP outage"));

        PaymentConfirmedEvent event = new PaymentConfirmedEvent(
                saved.getId(),
                saved.getPaymentMethodToken()
        );

        // Simulates a dispatch failure after confirm committed.
        assertDoesNotThrow(() -> pspDispatcher.onPaymentConfirmed(event));

        // Wait for the @Async thread to invoke the failing simulator.
        verify(pspSimulator, timeout(2000)).simulate("tok_visa_success");

        PaymentIntent reloaded = paymentIntentRepository.findById(saved.getId()).orElseThrow();
        assertEquals(PaymentStatus.PROCESSING, reloaded.getStatus());
        assertNull(reloaded.getPspReference());

        Integer txCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ?",
                Integer.class,
                saved.getId()
        );
        assertEquals(0, txCount);

        // Proves the stuck row is visible via a sweeper query (threshold = 0s for immediate test).
        Integer stuckCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                  FROM payment_intents
                 WHERE id = ?
                   AND status = 'PROCESSING'
                   AND updated_at <= now()
                """,
                Integer.class,
                saved.getId()
        );
        assertEquals(1, stuckCount);
    }
}
