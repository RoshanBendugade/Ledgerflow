
package com.roshan.ledgerflow;

import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "server.tomcat.threads.max=250",
                "server.tomcat.max-connections=500",
                "server.tomcat.accept-count=500",
                "psp.dispatch.enabled=false"
        }
)

@Import(TestcontainersConfiguration.class)
class PaymentIntentIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void shouldRejectInvalidPaymentRequest() throws Exception {

        String requestBody = """
                {
                    "amountMinor": -500,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC"
                }
                """;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "invalid-request-001")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(400, response.statusCode());

        assertTrue(response.body().contains("\"status\":400"));
        assertTrue(response.body().contains("\"error\":\"Bad Request\""));
        assertTrue(response.body().contains("\"message\":\"Validation failed\""));
        assertTrue(response.body().contains("\"merchantId\""));
        assertTrue(response.body().contains("\"amountMinor\""));
    }

    private UUID createMerchantAndPaymentIntent(String idempotencyKey) throws Exception {
        UUID merchantId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO merchants (id, name, email)
                VALUES (?, ?, ?)
                """,
                merchantId,
                "Confirm Test Merchant",
                "confirm-" + merchantId + "@example.com"
        );

        String requestBody = """
                {
                    "merchantId": "%s",
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "description": "Confirm test payment"
                }
                """.formatted(merchantId);

        HttpRequest postRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(
                postRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(201, response.statusCode());

        Matcher matcher = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\"")
                .matcher(response.body());
        assertTrue(matcher.find(), "Payment ID should be present");

        return UUID.fromString(matcher.group(1));
    }

    @Test
    void shouldReplayDuplicateConfirmRequestWithSameKey() throws Exception {
        UUID paymentId = createMerchantAndPaymentIntent("create-for-confirm-replay-001");

        HttpRequest confirmRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port +
                        "/v1/payment-intents/" + paymentId + "/confirm"))
                .header("Idempotency-Key", "confirm-same-key-001")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> firstResponse = httpClient.send(
                confirmRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        HttpResponse<String> secondResponse = httpClient.send(
                confirmRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(202, firstResponse.statusCode());
        assertEquals(202, secondResponse.statusCode());
        assertEquals(firstResponse.body(), secondResponse.body());
        assertTrue(firstResponse.body().contains("\"status\":\"PROCESSING\""));
    }

    @Test
    void shouldReturn400ForInvalidUuidPathVariable() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/not-a-uuid"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("\"status\":400"));
    }

    @Test
    void shouldReturn405ForUnsupportedHttpMethod() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .DELETE()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(405, response.statusCode());
        assertTrue(response.body().contains("\"status\":405"));
    }

    @Test
    void shouldReturn404ForUnknownUrl() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/does-not-exist"))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("\"status\":404"));
    }


    @Test
    void shouldGiveOne202AndOne409ForConcurrentConfirmsWithDifferentKeys() throws Exception {
        UUID paymentId = createMerchantAndPaymentIntent("create-for-confirm-concurrent-001");

        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                String key = "confirm-concurrent-key-" + i;
                futures.add(executor.submit(() -> {
                    readyLatch.countDown();
                    if (!startLatch.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start");
                    }

                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(URI.create("http://localhost:" + port +
                                    "/v1/payment-intents/" + paymentId + "/confirm"))
                            .header("Idempotency-Key", key)
                            .POST(HttpRequest.BodyPublishers.noBody())
                            .build();

                    return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
                }));
            }

            assertTrue(readyLatch.await(10, TimeUnit.SECONDS));
            startLatch.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                statuses.add(future.get(30, TimeUnit.SECONDS).statusCode());
            }
            Collections.sort(statuses);

            assertEquals(List.of(202, 409), statuses);

            String finalStatus = jdbcTemplate.queryForObject(
                    "SELECT status FROM payment_intents WHERE id = ?",
                    String.class,
                    paymentId
            );
            assertEquals("PROCESSING", finalStatus);
        } finally {
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void shouldRejectPaymentAmountBelow50Paise() throws Exception {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Tiny Amount Merchant",
                "tiny-" + merchantId + "@example.com"
        );

        String requestBody = """
                {
                    "merchantId": "%s",
                    "amountMinor": 49,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "description": "Too small for platform fee"
                }
                """.formatted(merchantId);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "tiny-amount-049")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("\"message\":\"Validation failed\""));
        assertTrue(response.body().contains("\"amountMinor\""));

        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payment_intents WHERE merchant_id = ?",
                Integer.class,
                merchantId
        );
        assertEquals(0, count);
    }


    @Test
    void shouldReturn409WithCodeWhenConfirmingAlreadyConfirmedPaymentSequentially() throws Exception {
        UUID paymentId = createMerchantAndPaymentIntent("create-for-seq-confirm-001");

        // 1. First confirm succeeds (202 -> PROCESSING).
        HttpRequest firstConfirm = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port +
                        "/v1/payment-intents/" + paymentId + "/confirm"))
                .header("Idempotency-Key", "seq-confirm-key-1")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> firstResponse = httpClient.send(
                firstConfirm,
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(202, firstResponse.statusCode());

        // 2. Second confirm with a NEW key hits InvalidStateTransitionException (not optimistic lock).
        HttpRequest secondConfirm = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port +
                        "/v1/payment-intents/" + paymentId + "/confirm"))
                .header("Idempotency-Key", "seq-confirm-key-2")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> secondResponse = httpClient.send(
                secondConfirm,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(409, secondResponse.statusCode());
        assertTrue(secondResponse.body().contains("\"code\":\"invalid_state_transition\""));
        assertTrue(secondResponse.body().contains("PROCESSING -> PROCESSING"));
    }

    @Test
    void shouldReturn400ForMalformedJson() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "malformed-json-001")
                .POST(HttpRequest.BodyPublishers.ofString("{not valid json"))
                .build();

        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("Malformed JSON request body"));
    }



    @Test
    void shouldReturnNotFoundForInvalidMerchant() throws Exception {

        String requestBody = """
                {
                    "merchantId": "%s",
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "description": "Test payment"
                }
                """.formatted(UUID.randomUUID());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "invalid-merchant-001")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("\"status\":404"));
        assertTrue(response.body().contains("\"error\":\"Not Found\""));
        assertTrue(response.body().contains("\"message\":\"Merchant not found\""));
    }

    @Test
    void shouldReturnNotFoundForInvalidPaymentIntent() throws Exception {

        UUID randomPaymentId = UUID.randomUUID();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port +
                        "/v1/payment-intents/" + randomPaymentId))
                .GET()
                .build();

        HttpResponse<String> response = httpClient.send(
                request,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(404, response.statusCode());
        assertTrue(response.body().contains("\"status\":404"));
        assertTrue(response.body().contains("\"error\":\"Not Found\""));
        assertTrue(response.body().contains("\"message\":\"Payment intent not found\""));
    }

    @Test
    void shouldCreateAndRetrievePaymentIntent() throws Exception {

        // 1. Create a merchant in the temporary test database.
        UUID merchantId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO merchants (id, name, email)
                VALUES (?, ?, ?)
                """,
                merchantId,
                "Test Merchant",
                "test-" + merchantId + "@example.com"
        );

        // 2. Prepare the payment creation request.
        String requestBody = """
                {
                    "merchantId": "%s",
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "description": "Integration test payment"
                }
                """.formatted(merchantId);

        HttpRequest postRequest = HttpRequest.newBuilder()
                .uri(URI.create(
                        "http://localhost:" + port + "/v1/payment-intents"
                ))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "create-payment-001")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        // 3. Send POST request.
        HttpResponse<String> postResponse = httpClient.send(
                postRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(201, postResponse.statusCode());

        // Extract the generated payment UUID from the response.
        Pattern pattern = Pattern.compile(
                "\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\""
        );

        Matcher matcher = pattern.matcher(postResponse.body());

        assertTrue(matcher.find(), "Payment ID should be present");

        UUID paymentId = UUID.fromString(matcher.group(1));

        // 4. Retrieve the payment using GET.
        HttpRequest getRequest = HttpRequest.newBuilder()
                .uri(URI.create(
                        "http://localhost:" + port
                                + "/v1/payment-intents/" + paymentId
                ))
                .GET()
                .build();

        HttpResponse<String> getResponse = httpClient.send(
                getRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(200, getResponse.statusCode());
        assertTrue(getResponse.body().contains(paymentId.toString()));
        assertTrue(getResponse.body().contains("50000"));
        assertTrue(getResponse.body().contains("REQUIRES_CONFIRMATION"));

        // 5. Verify that PostgreSQL actually stored the payment.
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM payment_intents
                WHERE id = ? AND merchant_id = ?
                """,
                Integer.class,
                paymentId,
                merchantId
        );

        assertEquals(1, count);
    }

    @Test
    void shouldReturnSameResponseForDuplicateIdempotentRequest() throws Exception {

        // 1. Create a merchant.
        UUID merchantId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO merchants (id, name, email)
                VALUES (?, ?, ?)
                """,
                merchantId,
                "Idempotency Test Merchant",
                "idem-" + merchantId + "@example.com"
        );

        // 2. Prepare the payment request.
        String requestBody = """
            {
                "merchantId": "%s",
                "amountMinor": 10000,
                "currency": "INR",
                "captureMethod": "AUTOMATIC",
                "description": "Idempotency test payment"
            }
            """.formatted(merchantId);

        // 3. Send the first POST request.
        HttpRequest firstRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "duplicate-payment-001")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> firstResponse = httpClient.send(
                firstRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        // 4. Send the exact same request with the same key.
        HttpRequest secondRequest = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "duplicate-payment-001")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        HttpResponse<String> secondResponse = httpClient.send(
                secondRequest,
                HttpResponse.BodyHandlers.ofString()
        );

        // 5. Both responses should be identical.
        assertEquals(201, firstResponse.statusCode());
        assertEquals(201, secondResponse.statusCode());

        assertEquals(firstResponse.body(), secondResponse.body());

        // 6. Verify only one payment was created.
        Integer count = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM payment_intents
                WHERE merchant_id = ?
                """,
                Integer.class,
                merchantId
        );

        assertEquals(1, count);
    }


    @Test
    void shouldHandle200ConcurrentIdenticalRequests() throws Exception {

        int numberOfRequests = 200;
        String idempotencyKey = "concurrent-payment-001";

        // 1. Create a merchant.
        UUID merchantId = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO merchants (id, name, email)
                VALUES (?, ?, ?)
                """,
                merchantId,
                "Concurrency Test Merchant",
                "concurrent-" + merchantId + "@example.com"
        );

        // 2. Prepare one identical request body for all 200 requests.
        String requestBody = """
            {
                "merchantId": "%s",
                "amountMinor": 25000,
                "currency": "INR",
                "captureMethod": "AUTOMATIC",
                "description": "Concurrent payment test"
            }
            """.formatted(merchantId);

        // 3. Create synchronization tools.
        CountDownLatch readyLatch = new CountDownLatch(numberOfRequests);
        CountDownLatch startLatch = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(numberOfRequests);

        List<Future<HttpResponse<String>>> futures = new ArrayList<>();

        try {

            // 4. Submit all 200 requests to the executor.
            for (int i = 0; i < numberOfRequests; i++) {

                Future<HttpResponse<String>> future = executor.submit(() -> {

                    // Signal that this worker is ready.
                    readyLatch.countDown();

                    // Wait until all workers are ready.
                    if (!startLatch.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException(
                                "Timed out waiting for concurrent start"
                        );
                    }

                    HttpRequest request = HttpRequest.newBuilder()
                            .uri(URI.create(
                                    "http://localhost:" + port +
                                            "/v1/payment-intents"
                            ))
                            .timeout(java.time.Duration.ofSeconds(90))
                            .header("Content-Type", "application/json")
                            .header("Idempotency-Key", idempotencyKey)
                            .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                            .build();

                    return httpClient.send(
                            request,
                            HttpResponse.BodyHandlers.ofString()
                    );
                });

                futures.add(future);
            }

            // 5. Wait until all 200 workers are ready.
            assertTrue(
                    readyLatch.await(30, TimeUnit.SECONDS),
                    "All workers should be ready before starting"
            );

            // 6. Release all workers together.
            startLatch.countDown();

            // 7. Collect and verify all responses.
            Pattern pattern = Pattern.compile(
                    "\"id\"\\s*:\\s*\"([0-9a-fA-F-]{36})\""
            );

            Set<UUID> paymentIds = new HashSet<>();

            for (Future<HttpResponse<String>> future : futures) {

                HttpResponse<String> response =
                        future.get(120, TimeUnit.SECONDS);

                assertEquals(
                        201,
                        response.statusCode(),
                        "Every request should return HTTP 201. Response: "
                                + response.body()
                );

                Matcher matcher = pattern.matcher(response.body());

                assertTrue(
                        matcher.find(),
                        "Every response should contain a payment ID"
                );

                paymentIds.add(UUID.fromString(matcher.group(1)));
            }

            // 8. All requests must return the same payment ID.
            assertEquals(
                    1,
                    paymentIds.size(),
                    "All 200 responses should contain the same payment ID"
            );

            UUID paymentId = paymentIds.iterator().next();

            // 9. Verify exactly one payment intent exists.
            Integer paymentCount = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM payment_intents
                    WHERE merchant_id = ?
                    """,
                    Integer.class,
                    merchantId
            );

            assertEquals(1, paymentCount);

            // 10. Verify exactly one idempotency record exists.
            Integer idempotencyCount = jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM idempotency_keys
                    WHERE merchant_id = ?
                      AND idem_key = ?
                    """,
                    Integer.class,
                    merchantId,
                    idempotencyKey
            );

            assertEquals(1, idempotencyCount);

            System.out.println(
                    "All 200 requests returned payment ID: " + paymentId
            );

        } finally {

            // Always release waiting workers and stop the executor.
            startLatch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }
    }


}
