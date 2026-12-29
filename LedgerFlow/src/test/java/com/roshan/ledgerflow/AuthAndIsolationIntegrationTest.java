package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
import com.roshan.ledgerflow.auth.GeneratedApiKey;
import com.roshan.ledgerflow.ledger.LedgerService;
import com.roshan.ledgerflow.money.Money;
import com.roshan.ledgerflow.payment.CaptureMethod;
import com.roshan.ledgerflow.payment.PaymentIntent;
import com.roshan.ledgerflow.payment.PaymentIntentRepository;
import com.roshan.ledgerflow.payment.PaymentStatus;
import com.roshan.ledgerflow.psp.PspSignatureVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.dispatch.enabled=false"
)
@Import(TestcontainersConfiguration.class)
class AuthAndIsolationIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private ApiKeyGenerator apiKeyGenerator;

    @Autowired
    private PspSignatureVerifier signatureVerifier;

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

    private Tenant seedTenant(String label, boolean revoked) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Merchant " + label,
                label + "-" + merchantId + "@example.com"
        );

        GeneratedApiKey generated = apiKeyGenerator.generate("TEST");
        jdbcTemplate.update(
                """
                INSERT INTO api_keys (id, merchant_id, name, mode, key_prefix, key_hash, revoked_at)
                VALUES (?, ?, 'Key', ?, ?, ?, ?)
                """,
                UUID.randomUUID(),
                merchantId,
                generated.mode(),
                generated.prefix(),
                generated.secretHash(),
                revoked ? new Timestamp(System.currentTimeMillis()) : null
        );

        return new Tenant(merchantId, generated.fullKey());
    }

    private PaymentIntent seedSucceededPayment(UUID merchantId, long amountPaise) {
        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Seeded payment",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment.markSucceeded();
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(saved);
        return saved;
    }

    private HttpResponse<String> get(String path, String apiKey) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .GET();
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String apiKey, String idemKey, String jsonBody) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody));
        if (apiKey != null) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        if (idemKey != null) {
            builder.header("Idempotency-Key", idemKey);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void noKeyWrongKeyAndRevokedKeyShouldReturn401() throws Exception {
        Tenant active = seedTenant("active", false);
        Tenant revoked = seedTenant("revoked", true);

        assertEquals(401, get("/v1/balance", null).statusCode());

        String wrongKey = active.apiKey().substring(0, active.apiKey().length() - 4) + "0000";
        assertEquals(401, get("/v1/balance", wrongKey).statusCode());

        assertEquals(401, get("/v1/balance", revoked.apiKey()).statusCode());
    }

    @Test
    void validKeyShouldReturn200() throws Exception {
        Tenant active = seedTenant("valid", false);

        HttpResponse<String> response = get("/v1/balance", active.apiKey());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(0L, objectMapper.readTree(response.body()).get("availableMinor").asLong());
    }

    @Test
    void merchantACannotReadMerchantBResources() throws Exception {
        Tenant merchantA = seedTenant("isoA", false);
        Tenant merchantB = seedTenant("isoB", false);

        PaymentIntent paymentB = seedSucceededPayment(merchantB.merchantId(), 50000);
        HttpResponse<String> refundB = post(
                "/v1/refunds",
                merchantB.apiKey(),
                "refund-b-" + UUID.randomUUID(),
                """
                {"paymentIntentId":"%s","amountMinor":10000}
                """.formatted(paymentB.getId())
        );
        assertEquals(201, refundB.statusCode(), refundB.body());
        String refundBId = objectMapper.readTree(refundB.body()).get("id").asString();

        assertEquals(404, get("/v1/payment-intents/" + paymentB.getId(), merchantA.apiKey()).statusCode());
        assertEquals(404, get("/v1/payment-intents/" + paymentB.getId() + "/events", merchantA.apiKey()).statusCode());
        assertEquals(404, get("/v1/refunds/" + refundBId, merchantA.apiKey()).statusCode());

        // Merchant A's ledger endpoint must not expose Merchant B's entries.
        HttpResponse<String> ledgerA = get("/v1/ledger/entries", merchantA.apiKey());
        assertEquals(200, ledgerA.statusCode(), ledgerA.body());
        assertEquals(0, objectMapper.readTree(ledgerA.body()).get("data").size());
    }

    @Test
    void listAndLedgerEndpointsShouldReturnOnlyOwnData() throws Exception {
        Tenant merchantA = seedTenant("ownA", false);
        Tenant merchantB = seedTenant("ownB", false);

        PaymentIntent paymentA = seedSucceededPayment(merchantA.merchantId(), 50000);
        PaymentIntent paymentB = seedSucceededPayment(merchantB.merchantId(), 50000);

        HttpResponse<String> listA = get("/v1/payment-intents", merchantA.apiKey());
        assertEquals(200, listA.statusCode(), listA.body());
        JsonNode listAData = objectMapper.readTree(listA.body()).get("data");
        assertEquals(1, listAData.size());
        assertEquals(paymentA.getId().toString(), listAData.get(0).get("id").asString());

        HttpResponse<String> ledgerA = get("/v1/ledger/entries", merchantA.apiKey());
        assertEquals(200, ledgerA.statusCode(), ledgerA.body());
        JsonNode ledgerAData = objectMapper.readTree(ledgerA.body()).get("data");
        assertEquals(1, ledgerAData.size());
        assertEquals(paymentA.getId().toString(), ledgerAData.get(0).get("paymentIntentId").asString());

        HttpResponse<String> listB = get("/v1/payment-intents", merchantB.apiKey());
        assertEquals(200, listB.statusCode(), listB.body());
        assertEquals(paymentB.getId().toString(),
                objectMapper.readTree(listB.body()).get("data").get(0).get("id").asString());
    }

    @Test
    void pspCallbackShouldStillUseHmacAndSucceedWithoutApiKey() throws Exception {
        Tenant tenant = seedTenant("cb", false);
        PaymentIntent payment = new PaymentIntent(
                tenant.merchantId(),
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Callback HMAC test",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment = paymentIntentRepository.saveAndFlush(payment);

        String body = """
                {
                    "paymentIntentId": "%s",
                    "pspReference": "psp_hmac_%s",
                    "outcome": "AUTHORIZED"
                }
                """.formatted(payment.getId(), UUID.randomUUID());

        // Unsigned callback fails with HMAC 401 (not API-key 401).
        HttpResponse<String> unsigned = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(401, unsigned.statusCode());
        assertTrue(unsigned.body().contains("PSP signature"));

        // Properly signed callback succeeds with 200 and no Bearer token.
        String sig = signatureVerifier.sign(body.getBytes(StandardCharsets.UTF_8));
        HttpResponse<String> signed = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                        .header("Content-Type", "application/json")
                        .header("X-PSP-Signature", sig)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, signed.statusCode(), signed.body());
        assertTrue(signed.body().contains("\"status\":\"SUCCEEDED\""));
    }

    @Test
    void sameIdempotencyKeyAcrossTwoMerchantsShouldNotCollide() throws Exception {
        Tenant merchantA = seedTenant("idemA", false);
        Tenant merchantB = seedTenant("idemB", false);

        String sharedKey = "shared-key-" + UUID.randomUUID();
        String body = """
                {
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "paymentMethodToken": "tok_visa_success",
                    "description": "Same key different merchant"
                }
                """;

        HttpResponse<String> respA = post("/v1/payment-intents", merchantA.apiKey(), sharedKey, body);
        HttpResponse<String> respB = post("/v1/payment-intents", merchantB.apiKey(), sharedKey, body);

        assertEquals(201, respA.statusCode(), respA.body());
        assertEquals(201, respB.statusCode(), respB.body());

        String idA = objectMapper.readTree(respA.body()).get("id").asString();
        String idB = objectMapper.readTree(respB.body()).get("id").asString();
        assertNotEquals(idA, idB, "Different merchants using the same idempotency key must get separate payments");
    }
}
