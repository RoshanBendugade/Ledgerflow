package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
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
import java.time.Duration;
import java.util.UUID;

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
class PaymentTimelineIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApiKeyGenerator apiKeyGenerator;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private TestMerchants.SeededMerchant createMerchant() {
        return TestMerchants.create(jdbcTemplate, apiKeyGenerator, "timeline");
    }

    private UUID createAndConfirm(TestMerchants.SeededMerchant merchant, String token) throws Exception {
        String body = """
                {
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "paymentMethodToken": "%s",
                    "description": "Timeline test"
                }
                """.formatted(token);

        HttpResponse<String> created = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
                        .header("Authorization", merchant.bearer())
                        .header("Content-Type", "application/json")
                        .header("Idempotency-Key", "tl-create-" + UUID.randomUUID())
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(201, created.statusCode(), created.body());
        UUID id = UUID.fromString(objectMapper.readTree(created.body()).get("id").asString());

        HttpResponse<String> confirmed = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + id + "/confirm"))
                        .header("Authorization", merchant.bearer())
                        .header("Idempotency-Key", "tl-confirm-" + UUID.randomUUID())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(202, confirmed.statusCode(), confirmed.body());
        return id;
    }

    private HttpResponse<String> getEvents(TestMerchants.SeededMerchant merchant, UUID paymentId) throws Exception {
        return httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentId + "/events"))
                        .header("Authorization", merchant.bearer())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    @Test
    void shouldRecordFullSuccessTimelineInOrder() throws Exception {
        var merchant = createMerchant();
        UUID paymentId = createAndConfirm(merchant, "tok_visa_success");

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            HttpResponse<String> resp = getEvents(merchant, paymentId);
            assertEquals(200, resp.statusCode());
            JsonNode events = objectMapper.readTree(resp.body());
            assertEquals(3, events.size());
            assertEquals("created", events.get(0).get("type").asString());
            assertEquals("REQUIRES_CONFIRMATION", events.get(0).get("toStatus").asString());
            assertEquals("confirmed", events.get(1).get("type").asString());
            assertEquals("PROCESSING", events.get(1).get("toStatus").asString());
            assertEquals("captured", events.get(2).get("type").asString());
            assertEquals("SUCCEEDED", events.get(2).get("toStatus").asString());
        });
    }

    @Test
    void shouldRecordFailureCodeOnFailedEvent() throws Exception {
        var merchant = createMerchant();
        UUID paymentId = createAndConfirm(merchant, "tok_timeout");

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            HttpResponse<String> resp = getEvents(merchant, paymentId);
            assertEquals(200, resp.statusCode());
            JsonNode events = objectMapper.readTree(resp.body());
            assertEquals(3, events.size());
            assertEquals("failed", events.get(2).get("type").asString());
            assertEquals("FAILED", events.get(2).get("toStatus").asString());
            assertEquals("psp_timeout", events.get(2).get("data").get("failureCode").asString());
        });
    }

    @Test
    void shouldReturn404ForUnknownPaymentEvents() throws Exception {
        var merchant = createMerchant();
        HttpResponse<String> resp = getEvents(merchant, UUID.randomUUID());
        assertEquals(404, resp.statusCode());
    }
}
