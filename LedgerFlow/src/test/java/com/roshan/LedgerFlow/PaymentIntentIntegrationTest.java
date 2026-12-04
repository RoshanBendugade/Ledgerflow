
package com.roshan.LedgerFlow;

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

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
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

}
