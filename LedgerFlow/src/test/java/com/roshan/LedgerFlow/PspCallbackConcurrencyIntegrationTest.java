package com.roshan.LedgerFlow;

import com.roshan.LedgerFlow.money.Money;
import com.roshan.LedgerFlow.payment.CaptureMethod;
import com.roshan.LedgerFlow.payment.PaymentIntent;
import com.roshan.LedgerFlow.payment.PaymentIntentRepository;
import com.roshan.LedgerFlow.payment.PaymentStatus;
import com.roshan.LedgerFlow.psp.PspSignatureVerifier;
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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.callback.secret=test-psp-callback-secret"
)
@Import(TestcontainersConfiguration.class)
class PspCallbackConcurrencyIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PspSignatureVerifier signatureVerifier;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void shouldHandle20ParallelIdenticalCallbacksSafely() throws Exception {
        int callbackCount = 20;

        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Concurrent Callback Merchant",
                "cb-conc-" + merchantId + "@example.com"
        );

        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "Concurrent callback test"
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment = paymentIntentRepository.saveAndFlush(payment);

        String pspRef = "psp_conc_" + UUID.randomUUID();
        String body = """
                {
                    "paymentIntentId": "%s",
                    "pspReference": "%s",
                    "outcome": "AUTHORIZED"
                }
                """.formatted(payment.getId(), pspRef);
        String signature = signatureVerifier.sign(body.getBytes(StandardCharsets.UTF_8));

        CountDownLatch readyLatch = new CountDownLatch(callbackCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(callbackCount);

        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < callbackCount; i++) {
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    if (!startLatch.await(15, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }

                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                            .header("Content-Type", "application/json")
                            .header("X-PSP-Signature", signature)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();

                    return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                }));
            }

            assertTrue(readyLatch.await(15, TimeUnit.SECONDS));
            startLatch.countDown();

            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(30, TimeUnit.SECONDS);
                assertEquals(200, response.statusCode(),
                        "Expected 200 for parallel duplicate callback, got: " + response.body());
                assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
            }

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

            PaymentIntent finalPayment = paymentIntentRepository.findById(payment.getId()).orElseThrow();
            assertEquals(PaymentStatus.SUCCEEDED, finalPayment.getStatus());
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }
}
