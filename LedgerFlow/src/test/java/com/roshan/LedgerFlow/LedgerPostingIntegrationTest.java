package com.roshan.LedgerFlow;

import com.roshan.LedgerFlow.ledger.LedgerService;
import com.roshan.LedgerFlow.money.Money;
import com.roshan.LedgerFlow.payment.CaptureMethod;
import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentIntentRepository;
import com.roshan.LedgerFlow.payment.PaymentStatus;
import com.roshan.LedgerFlow.psp.PspCallbackRequest;
import com.roshan.LedgerFlow.psp.PspCallbackService;
import com.roshan.LedgerFlow.psp.PspOutcome;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class LedgerPostingIntegrationTest {

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private PspCallbackService pspCallbackService;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private PaymentIntent createProcessingPayment(long amountPaise) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Ledger Test Merchant",
                "ledger-" + merchantId + "@example.com"
        );

        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "Ledger posting test"
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        return paymentIntentRepository.saveAndFlush(payment);
    }

    @Test
    void integrityQueriesShouldReturnZeroRowsAfterCapture() {
        PaymentIntent payment = createProcessingPayment(50000);

        pspCallbackService.handleCallback(new PspCallbackRequest(
                payment.getId(),
                "psp_ref_" + UUID.randomUUID(),
                PspOutcome.AUTHORIZED,
                null
        ));

        // 1) Every ledger transaction balances (debits == credits).
        var unbalanced = jdbcTemplate.queryForList(
                """
                SELECT transaction_id
                  FROM ledger_entries
                 GROUP BY transaction_id
                HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0
                """
        );
        assertTrue(unbalanced.isEmpty(), "Expected no unbalanced transactions");

        // 2) Cached balances match derived sum of ledger entries.
        var drifted = jdbcTemplate.queryForList(
                """
                SELECT a.id, a.balance_minor,
                       COALESCE(SUM(CASE WHEN e.direction = a.normal_side THEN e.amount_minor ELSE -e.amount_minor END), 0) AS derived
                  FROM accounts a
                  LEFT JOIN ledger_entries e ON e.account_id = a.id
                 GROUP BY a.id, a.balance_minor
                HAVING a.balance_minor <> COALESCE(SUM(CASE WHEN e.direction = a.normal_side THEN e.amount_minor ELSE -e.amount_minor END), 0)
                """
        );
        assertTrue(drifted.isEmpty(), "Expected no balance drift");

        // Verify 3 entries were created for this payment's transaction.
        Integer entryCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                  FROM ledger_entries e
                  JOIN ledger_transactions t ON t.id = e.transaction_id
                 WHERE t.payment_intent_id = ?
                """,
                Integer.class,
                payment.getId()
        );
        assertEquals(3, entryCount);
    }

    @Test
    void shouldRejectDuplicatePostingKey() {
        PaymentIntent payment = createProcessingPayment(50000);
        String postingKey = "capture:dup-test:" + payment.getId();

        ledgerService.postPaymentCaptureWithKey(payment, postingKey);

        assertThrows(
                DataIntegrityViolationException.class,
                () -> ledgerService.postPaymentCaptureWithKey(payment, postingKey)
        );
    }

    @Test
    void duplicateCallbackShouldPostLedgerOnlyOnce() {
        PaymentIntent payment = createProcessingPayment(50000);

        PspCallbackRequest callback = new PspCallbackRequest(
                payment.getId(),
                "psp_ref_" + UUID.randomUUID(),
                PspOutcome.AUTHORIZED,
                null
        );

        pspCallbackService.handleCallback(callback);
        pspCallbackService.handleCallback(callback);

        Integer txCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ?",
                Integer.class,
                payment.getId()
        );
        assertEquals(1, txCount);

        Integer entryCount = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                  FROM ledger_entries e
                  JOIN ledger_transactions t ON t.id = e.transaction_id
                 WHERE t.payment_intent_id = ?
                """,
                Integer.class,
                payment.getId()
        );
        assertEquals(3, entryCount);
    }
}
