package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
import com.roshan.ledgerflow.auth.GeneratedApiKey;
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
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.dispatch.enabled=false"
)
@Import(TestcontainersConfiguration.class)
class TenantIsolationIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ApiKeyGenerator apiKeyGenerator;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private LedgerService ledgerService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private record Tenant(UUID merchantId, String apiKey) {}

    private Tenant seedTenant(String label) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Tenant " + label,
                label + "-" + merchantId + "@example.com"
        );
        GeneratedApiKey key = apiKeyGenerator.generate("TEST");
        jdbcTemplate.update(
                """
                INSERT INTO api_keys (id, merchant_id, name, mode, key_prefix, key_hash)
                VALUES (?, ?, 'Key', ?, ?, ?)
                """,
                UUID.randomUUID(),
                merchantId,
                key.mode(),
                key.prefix(),
                key.secretHash()
        );
        return new Tenant(merchantId, key.fullKey());
    }

    @Test
    void merchantBShouldGet404ForAllOfMerchantAResources() throws Exception {
        Tenant merchantA = seedTenant("a");
        Tenant merchantB = seedTenant("b");

        // Create and capture a payment for Merchant A.
        PaymentIntent paymentA = new PaymentIntent(
                merchantA.merchantId(),
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Merchant A payment",
                null
        );
        paymentA.transitionTo(PaymentStatus.PROCESSING);
        paymentA.markSucceeded();
        paymentA = paymentIntentRepository.saveAndFlush(paymentA);
        ledgerService.postPaymentCapture(paymentA);

        // Refund part of Merchant A's payment using Merchant A's key.
        HttpResponse<String> refundA = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/refunds"))
                        .header("Authorization", "Bearer " + merchantA.apiKey())
                        .header("Idempotency-Key", "iso-refund-" + UUID.randomUUID())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"paymentIntentId":"%s","amountMinor":10000}
                                """.formatted(paymentA.getId())))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, refundA.statusCode(), refundA.body());
        String refundAId = objectMapper.readTree(refundA.body()).get("id").asString();

        // Merchant B must get 404 (never 403) on every Merchant A resource.
        HttpResponse<String> getPayment = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentA.getId()))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, getPayment.statusCode());

        HttpResponse<String> confirmPayment = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentA.getId() + "/confirm"))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .header("Idempotency-Key", "iso-confirm-b")
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, confirmPayment.statusCode());

        HttpResponse<String> getEvents = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentA.getId() + "/events"))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, getEvents.statusCode());

        HttpResponse<String> refundOther = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/refunds"))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .header("Idempotency-Key", "iso-refund-b")
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("""
                                {"paymentIntentId":"%s","amountMinor":5000}
                                """.formatted(paymentA.getId())))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, refundOther.statusCode());

        HttpResponse<String> getRefund = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/refunds/" + refundAId))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(404, getRefund.statusCode());

        // List/balance/ledger endpoints for Merchant B see only Merchant B (empty / 0).
        HttpResponse<String> listB = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, listB.statusCode());
        assertEquals(0, objectMapper.readTree(listB.body()).get("data").size());

        HttpResponse<String> balB = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/balance"))
                        .header("Authorization", "Bearer " + merchantB.apiKey())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, balB.statusCode());
        assertEquals(0L, objectMapper.readTree(balB.body()).get("availableMinor").asLong());
    }
}
