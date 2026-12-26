package com.roshan.LedgerFlow;

import com.roshan.LedgerFlow.payment.CaptureMethod;
import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentIntentRepository;
import com.roshan.LedgerFlow.payment.PaymentStatus;
import com.roshan.LedgerFlow.psp.PspCallbackRequest;
import com.roshan.LedgerFlow.psp.PspCallbackService;
import com.roshan.LedgerFlow.psp.PspOutcome;
import com.roshan.LedgerFlow.money.Money;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class PspCallbackIntegrationTest {

    @Autowired
    private PspCallbackService pspCallbackService;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private PaymentIntent createProcessingPayment(CaptureMethod captureMethod) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "PSP Test Merchant",
                "psp-" + merchantId + "@example.com"
        );

        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(50000),
                "INR",
                captureMethod,
                "PSP callback test"
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        return paymentIntentRepository.saveAndFlush(payment);
    }

    @Test
    void duplicateCallbackShouldChangeNothing() {
        PaymentIntent payment = createProcessingPayment(CaptureMethod.AUTOMATIC);

        PspCallbackRequest first = new PspCallbackRequest(
                payment.getId(),
                "psp_ref_" + UUID.randomUUID(),
                PspOutcome.AUTHORIZED,
                null
        );
        PaymentIntent afterFirst = pspCallbackService.handleCallback(first);

        assertEquals(PaymentStatus.SUCCEEDED, afterFirst.getStatus());
        assertEquals(50000, afterFirst.getAmountCapturedMinor());
        long versionAfterFirst = afterFirst.getVersion();
        String refAfterFirst = afterFirst.getPspReference();

        // Duplicate callback with a different outcome & ref must be ignored completely.
        PspCallbackRequest duplicate = new PspCallbackRequest(
                payment.getId(),
                "psp_ref_other_" + UUID.randomUUID(),
                PspOutcome.DECLINED,
                "card_declined"
        );
        PaymentIntent afterDuplicate = pspCallbackService.handleCallback(duplicate);

        assertEquals(PaymentStatus.SUCCEEDED, afterDuplicate.getStatus());
        assertEquals(versionAfterFirst, afterDuplicate.getVersion());
        assertEquals(refAfterFirst, afterDuplicate.getPspReference());
        assertNull(afterDuplicate.getFailureCode());
    }

    @Test
    void declinedCallbackShouldMarkPaymentFailed() {
        PaymentIntent payment = createProcessingPayment(CaptureMethod.AUTOMATIC);

        PspCallbackRequest callback = new PspCallbackRequest(
                payment.getId(),
                "psp_ref_" + UUID.randomUUID(),
                PspOutcome.DECLINED,
                "card_declined"
        );
        PaymentIntent result = pspCallbackService.handleCallback(callback);

        assertEquals(PaymentStatus.FAILED, result.getStatus());
        assertEquals("card_declined", result.getFailureCode());
        assertEquals(0, result.getAmountCapturedMinor());
    }
}
