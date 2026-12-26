package com.roshan.ledgerflow;

import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "psp.dispatch.enabled=true",
                "psp.dispatch.delay-ms=0"
        }
)
@Import(TestcontainersConfiguration.class)
class PaymentEndToEndIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private UUID createMerchant(String label) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "E2E Merchant " + label,
                "e2e-" + label + "-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private UUID createAndConfirmPayment(UUID merchantId, long amountMinor, String token) throws Exception {
        String createBody = """
                {
                    "merchantId": "%s",
                    "amountMinor": %d,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "paymentMethodToken": "%s",
                    "description": "E2E flow for %s"
                }
                """.formatted(merchantId, amountMinor, token, token);

        HttpRequest createRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "e2e-create-" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString(createBody))
                .build();

        HttpResponse<String> createResponse = httpClient.send(
                createRequest,
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, createResponse.statusCode(), createResponse.body());

        Matcher matcher = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"")
                .matcher(createResponse.body());
        assertTrue(matcher.find(), "Payment ID should be present in create response");
        UUID paymentId = UUID.fromString(matcher.group(1));

        HttpRequest confirmRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentId + "/confirm"))
                .header("Idempotency-Key", "e2e-confirm-" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> confirmResponse = httpClient.send(
                confirmRequest,
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(202, confirmResponse.statusCode(), confirmResponse.body());

        return paymentId;
    }

    private long getPlatformBalance(String accountType) {
        return jdbcTemplate.queryForObject(
                """
                SELECT balance_minor
                  FROM accounts
                 WHERE merchant_id IS NULL
                   AND type = ?
                   AND currency = 'INR'
                """,
                Long.class,
                accountType
        );
    }

    @Test
    void tokVisaSuccessShouldSucceedPostBalancedLedgerAndUpdateBalances() throws Exception {
        long feesBefore = getPlatformBalance("PLATFORM_FEES");
        long clearingBefore = getPlatformBalance("PSP_CLEARING");

        UUID merchantId = createMerchant("success");
        UUID paymentId = createAndConfirmPayment(merchantId, 50000, "tok_visa_success");

        await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> {
                    PaymentIntent payment = paymentIntentRepository.findById(paymentId).orElseThrow();
                    assertEquals(PaymentStatus.SUCCEEDED, payment.getStatus());
                });

        Long merchantBalance = jdbcTemplate.queryForObject(
                """
                SELECT balance_minor
                  FROM accounts
                 WHERE merchant_id = ?
                   AND type = 'MERCHANT_AVAILABLE'
                   AND currency = 'INR'
                """,
                Long.class,
                merchantId
        );
        assertEquals(49000L, merchantBalance);
        assertEquals(1000L, getPlatformBalance("PLATFORM_FEES") - feesBefore);
        assertEquals(50000L, getPlatformBalance("PSP_CLEARING") - clearingBefore);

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
    }

    @Test
    void tokDeclinedShouldFailWithNoLedgerRows() throws Exception {
        UUID merchantId = createMerchant("declined");
        UUID paymentId = createAndConfirmPayment(merchantId, 50000, "tok_declined");

        await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> {
                    PaymentIntent payment = paymentIntentRepository.findById(paymentId).orElseThrow();
                    assertEquals(PaymentStatus.FAILED, payment.getStatus());
                });

        Integer txCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ?",
                Integer.class,
                paymentId
        );
        assertEquals(0, txCount);
    }

    @Test
    void tokTimeoutShouldFailWithPspTimeoutCode() throws Exception {
        UUID merchantId = createMerchant("timeout");
        UUID paymentId = createAndConfirmPayment(merchantId, 50000, "tok_timeout");

        await()
                .atMost(Duration.ofSeconds(5))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(() -> {
                    PaymentIntent payment = paymentIntentRepository.findById(paymentId).orElseThrow();
                    assertEquals(PaymentStatus.FAILED, payment.getStatus());
                    assertEquals("psp_timeout", payment.getFailureCode());
                });

        Integer txCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ?",
                Integer.class,
                paymentId
        );
        assertEquals(0, txCount);
    }
}
