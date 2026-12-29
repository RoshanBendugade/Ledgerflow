package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import org.junit.jupiter.api.AfterEach;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.dispatch.enabled=false"
)
@Import(TestcontainersConfiguration.class)
class RefundIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApiKeyGenerator apiKeyGenerator;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private TestMerchants.SeededMerchant createMerchant() {
        return TestMerchants.create(jdbcTemplate, apiKeyGenerator, "refund");
    }

    @AfterEach
    void assertLedgerIntegrity() {
        var unbalanced = jdbcTemplate.queryForList(
                """
                SELECT transaction_id
                  FROM ledger_entries
                 GROUP BY transaction_id
                HAVING SUM(CASE direction WHEN 'DEBIT' THEN amount_minor ELSE -amount_minor END) <> 0
                """
        );
        assertTrue(unbalanced.isEmpty(), "Unbalanced ledger transactions found: " + unbalanced);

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
        assertTrue(drifted.isEmpty(), "Account balance drift found: " + drifted);
    }

    private PaymentIntent createSucceededPayment(UUID merchantId, long amountPaise) {
        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Payment for refund test",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment.markSucceeded();
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(saved);
        return saved;
    }

    private HttpResponse<String> postRefund(
            TestMerchants.SeededMerchant merchant,
            String idempotencyKey,
            String jsonBody
    ) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/refunds"))
                .header("Authorization", merchant.bearer())
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldPartiallyRefundSucceededPaymentAndUpdateBalance() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 20000,
                    "reason": "customer_request"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund(merchant, "refund-partial-001", body);

        assertEquals(201, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(response.body().contains("\"amountMinor\":20000"));

        Long refunded = jdbcTemplate.queryForObject(
                "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                Long.class,
                payment.getId()
        );
        assertEquals(20000L, refunded);

        Long merchantBalance = jdbcTemplate.queryForObject(
                "SELECT balance_minor FROM accounts WHERE merchant_id = ? AND type = 'MERCHANT_AVAILABLE'",
                Long.class,
                merchant.merchantId()
        );
        assertEquals(29000L, merchantBalance);
    }

    @Test
    void shouldReturn422WhenRefundingAgainAfterFullRefund() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);
        createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "reason": "full_refund"
                }
                """.formatted(payment.getId());

        HttpResponse<String> first = postRefund(merchant, "refund-after-full-1", body);
        assertEquals(201, first.statusCode(), first.body());

        HttpResponse<String> second = postRefund(merchant, "refund-after-full-2", body);
        assertEquals(422, second.statusCode(), second.body());
        assertTrue(second.body().contains("\"code\":\"amount_exceeds_refundable\""));

        Long refunded = jdbcTemplate.queryForObject(
                "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                Long.class,
                payment.getId()
        );
        assertEquals(50000L, refunded);

        Integer refundRows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refunds WHERE payment_intent_id = ?",
                Integer.class,
                payment.getId()
        );
        assertEquals(1, refundRows);
    }

    @Test
    void shouldHandle20ParallelRefundRequestsWithSameIdempotencyKey() throws Exception {
        int totalRequests = 20;
        String sharedKey = "refund-same-key-parallel-001";

        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 10000,
                    "reason": "parallel_same_key"
                }
                """.formatted(payment.getId());

        CountDownLatch readyLatch = new CountDownLatch(totalRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < totalRequests; i++) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    if (!startLatch.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }
                    return postRefund(merchant, sharedKey, body);
                }));
            }

            assertTrue(readyLatch.await(15, TimeUnit.SECONDS));
            startLatch.countDown();

            Pattern idPattern = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"");
            Set<UUID> refundIds = new HashSet<>();

            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);
                assertEquals(201, response.statusCode(),
                        "Expected 201 for parallel same-key refund, got: " + response.body());
                Matcher matcher = idPattern.matcher(response.body());
                assertTrue(matcher.find(), "Refund ID should be present in response");
                refundIds.add(UUID.fromString(matcher.group(1)));
            }

            assertEquals(1, refundIds.size(), "All 20 responses must return the same refund ID");

            Integer refundRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM refunds WHERE payment_intent_id = ?",
                    Integer.class,
                    payment.getId()
            );
            assertEquals(1, refundRows);

            Integer refundTxCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ? AND type = 'REFUND'",
                    Integer.class,
                    payment.getId()
            );
            assertEquals(1, refundTxCount);

            Long refunded = jdbcTemplate.queryForObject(
                    "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                    Long.class,
                    payment.getId()
            );
            assertEquals(10000L, refunded);
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldAllowExactly5Of20ParallelRefundsAndKeepLedgerBalanced() throws Exception {
        int totalRequests = 20;
        long refundAmount = 10000L;

        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);
        createSucceededPayment(merchant.merchantId(), 50000);

        CountDownLatch readyLatch = new CountDownLatch(totalRequests);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(totalRequests);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < totalRequests; i++) {
                String key = "refund-20-parallel-key-" + i;
                String body = """
                        {
                            "paymentIntentId": "%s",
                            "amountMinor": %d,
                            "reason": "parallel_stress_test"
                        }
                        """.formatted(payment.getId(), refundAmount);

                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    if (!startLatch.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }
                    return postRefund(merchant, key, body);
                }));
            }

            assertTrue(readyLatch.await(15, TimeUnit.SECONDS));
            startLatch.countDown();

            int createdCount = 0;
            int rejectedCount = 0;

            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);
                if (response.statusCode() == 201) {
                    createdCount++;
                } else if (response.statusCode() == 422) {
                    assertTrue(response.body().contains("\"code\":\"amount_exceeds_refundable\""),
                            "Unexpected 422 body: " + response.body());
                    rejectedCount++;
                } else {
                    fail("Unexpected status " + response.statusCode() + ": " + response.body());
                }
            }

            assertEquals(5, createdCount);
            assertEquals(15, rejectedCount);

            Long refunded = jdbcTemplate.queryForObject(
                    "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                    Long.class,
                    payment.getId()
            );
            assertEquals(50000L, refunded);

            Integer refundRows = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM refunds WHERE payment_intent_id = ?",
                    Integer.class,
                    payment.getId()
            );
            assertEquals(5, refundRows);

            Integer refundTxCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM ledger_transactions WHERE payment_intent_id = ? AND type = 'REFUND'",
                    Integer.class,
                    payment.getId()
            );
            assertEquals(5, refundTxCount);
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldAllowOnlyOneOfTwoConcurrentRefundsExceedingTotal() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);
        createSucceededPayment(merchant.merchantId(), 50000);

        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < 2; i++) {
                String key = "refund-concurrent-key-" + i;
                String body = """
                        {
                            "paymentIntentId": "%s",
                            "amountMinor": 30000,
                            "reason": "concurrent_test"
                        }
                        """.formatted(payment.getId());

                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    if (!startLatch.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }
                    return postRefund(merchant, key, body);
                }));
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
            startLatch.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);
                statuses.add(response.statusCode());
                if (response.statusCode() == 422) {
                    assertTrue(response.body().contains("\"code\":\"amount_exceeds_refundable\""));
                }
            }
            Collections.sort(statuses);
            assertEquals(List.of(201, 422), statuses);

            Long refunded = jdbcTemplate.queryForObject(
                    "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                    Long.class,
                    payment.getId()
            );
            assertEquals(30000L, refunded);

            Integer refundCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM refunds WHERE payment_intent_id = ?",
                    Integer.class,
                    payment.getId()
            );
            assertEquals(1, refundCount);
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldRefundFullRemainingAmountWhenAmountOmitted() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);
        createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "reason": "full_refund"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund(merchant, "refund-full-001", body);

        assertEquals(201, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(response.body().contains("\"amountMinor\":50000"));

        Long refunded = jdbcTemplate.queryForObject(
                "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                Long.class,
                payment.getId()
        );
        assertEquals(50000L, refunded);
    }

    @Test
    void shouldReturn409WhenPaymentIsNotSucceeded() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = new PaymentIntent(
                merchant.merchantId(),
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Still processing",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment = paymentIntentRepository.saveAndFlush(payment);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 10000,
                    "reason": "too_early"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund(merchant, "refund-not-succeeded-001", body);
        assertEquals(409, response.statusCode(), response.body());
    }

    @Test
    void shouldReturn422WhenAmountExceedsRefundable() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        HttpResponse<String> first = postRefund(merchant, "refund-exceed-001", """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 30000,
                    "reason": "first_partial"
                }
                """.formatted(payment.getId()));
        assertEquals(201, first.statusCode(), first.body());

        HttpResponse<String> second = postRefund(merchant, "refund-exceed-002", """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 25000,
                    "reason": "too_much"
                }
                """.formatted(payment.getId()));

        assertEquals(422, second.statusCode(), second.body());
        assertTrue(second.body().contains("\"code\":\"amount_exceeds_refundable\""));
    }

    @Test
    void shouldReturn422WhenMerchantBalanceIsInsufficient() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 50000,
                    "reason": "exceeds_merchant_balance"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund(merchant, "refund-low-balance-001", body);
        assertEquals(422, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"insufficient_balance\""));
    }

    @Test
    void shouldGetExistingRefundById() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        HttpResponse<String> created = postRefund(merchant, "refund-get-001", """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 15000,
                    "reason": "get_by_id_test"
                }
                """.formatted(payment.getId()));
        assertEquals(201, created.statusCode(), created.body());

        Matcher matcher = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"")
                .matcher(created.body());
        assertTrue(matcher.find(), "Refund ID should be present");
        String refundId = matcher.group(1);

        HttpRequest getRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/refunds/" + refundId))
                .header("Authorization", merchant.bearer())
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(getRequest, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains(refundId));
        assertTrue(response.body().contains("\"amountMinor\":15000"));
        assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(response.body().contains("\"reason\":\"get_by_id_test\""));
    }

    @Test
    void shouldReturn404ForUnknownRefundId() throws Exception {
        var merchant = createMerchant();

        HttpRequest getRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/refunds/" + UUID.randomUUID()))
                .header("Authorization", merchant.bearer())
                .GET()
                .build();
        HttpResponse<String> response = httpClient.send(getRequest, HttpResponse.BodyHandlers.ofString());

        assertEquals(404, response.statusCode(), response.body());
        assertTrue(response.body().contains("Refund not found"));
    }

    @Test
    void shouldReplayDuplicateRefundRequestWithSameIdempotencyKey() throws Exception {
        var merchant = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchant.merchantId(), 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 10000,
                    "reason": "duplicate_test"
                }
                """.formatted(payment.getId());

        HttpResponse<String> first = postRefund(merchant, "refund-replay-001", body);
        HttpResponse<String> second = postRefund(merchant, "refund-replay-001", body);

        assertEquals(201, first.statusCode(), first.body());
        assertEquals(201, second.statusCode(), second.body());
        assertEquals(first.body(), second.body());
        assertEquals("true", second.headers().firstValue("Idempotent-Replayed").orElse(""));

        Integer refundCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM refunds WHERE payment_intent_id = ?",
                Integer.class,
                payment.getId()
        );
        assertEquals(1, refundCount);
    }
}
