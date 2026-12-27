package com.roshan.ledgerflow;

import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.CaptureMethod;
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
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;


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

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private UUID createMerchant() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Refund Test Merchant",
                "refund-" + merchantId + "@example.com"
        );
        return merchantId;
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

    private HttpResponse<String> postRefund(String idempotencyKey, String jsonBody) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/refunds"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldPartiallyRefundSucceededPaymentAndUpdateBalance() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 20000,
                    "reason": "customer_request"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund("refund-partial-001", body);

        assertEquals(201, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
        assertTrue(response.body().contains("\"amountMinor\":20000"));

        Long refunded = jdbcTemplate.queryForObject(
                "SELECT amount_refunded_minor FROM payment_intents WHERE id = ?",
                Long.class,
                payment.getId()
        );
        assertEquals(20000L, refunded);

        // 50000 captured - 1000 fee = 49000 available; after 20000 refund -> 29000.
        Long merchantBalance = jdbcTemplate.queryForObject(
                "SELECT balance_minor FROM accounts WHERE merchant_id = ? AND type = 'MERCHANT_AVAILABLE'",
                Long.class,
                merchantId
        );
        assertEquals(29000L, merchantBalance);
    }

    @Test
    void shouldAllowOnlyOneOfTwoConcurrentRefundsExceedingTotal() throws Exception {
        UUID merchantId = createMerchant();
        // Second capture ensures merchant balance covers 60000+ so only refundable cap triggers.
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);
        createSucceededPayment(merchantId, 50000);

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
                    return postRefund(key, body);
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
        UUID merchantId = createMerchant();
        // Two captures so MERCHANT_AVAILABLE (98000) covers a full 50000 refund.
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);
        createSucceededPayment(merchantId, 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "reason": "full_refund"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund("refund-full-001", body);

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
        UUID merchantId = createMerchant();
        PaymentIntent payment = new PaymentIntent(
                merchantId,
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

        HttpResponse<String> response = postRefund("refund-not-succeeded-001", body);

        assertEquals(409, response.statusCode(), response.body());
    }

    @Test
    void shouldReturn422WhenAmountExceedsRefundable() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);

        // Refund 30000 first -> 20000 remaining.
        HttpResponse<String> first = postRefund("refund-exceed-001", """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 30000,
                    "reason": "first_partial"
                }
                """.formatted(payment.getId()));
        assertEquals(201, first.statusCode(), first.body());

        // Second refund of 25000 exceeds remaining 20000.
        HttpResponse<String> second = postRefund("refund-exceed-002", """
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
        UUID merchantId = createMerchant();
        // Single 50000 capture -> MERCHANT_AVAILABLE is only 49000 after 2% fee.
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 50000,
                    "reason": "exceeds_merchant_balance"
                }
                """.formatted(payment.getId());

        HttpResponse<String> response = postRefund("refund-low-balance-001", body);

        assertEquals(422, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"code\":\"insufficient_balance\""));
    }

    @Test
    void shouldReplayDuplicateRefundRequestWithSameIdempotencyKey() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent payment = createSucceededPayment(merchantId, 50000);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "amountMinor": 10000,
                    "reason": "duplicate_test"
                }
                """.formatted(payment.getId());

        HttpResponse<String> first = postRefund("refund-replay-001", body);
        HttpResponse<String> second = postRefund("refund-replay-001", body);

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
