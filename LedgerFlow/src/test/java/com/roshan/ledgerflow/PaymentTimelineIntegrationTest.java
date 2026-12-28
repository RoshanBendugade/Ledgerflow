package com.roshan.ledgerflow;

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
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private UUID createMerchant() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Timeline Merchant",
                "timeline-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private UUID createAndConfirm(UUID merchantId, String token) throws Exception {
        String body = """
                {
                    "merchantId": "%s",
                    "amountMinor": 50000,
                    "currency": "INR",
                    "captureMethod": "AUTOMATIC",
                    "paymentMethodToken": "%s",
                    "description": "Timeline test"
                }
                """.formatted(merchantId, token);

        HttpResponse<String> created = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents"))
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
                        .header("Idempotency-Key", "tl-confirm-" + UUID.randomUUID())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(202, confirmed.statusCode(), confirmed.body());
        return id;
    }

    private HttpResponse<String> getEvents(UUID paymentId) throws Exception {
        return httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/v1/payment-intents/" + paymentId + "/events"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
    }

    @Test
    void shouldRecordFullSuccessTimelineInOrder() throws Exception {
        UUID paymentId = createAndConfirm(createMerchant(), "tok_visa_success");

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            HttpResponse<String> resp = getEvents(paymentId);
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
        UUID paymentId = createAndConfirm(createMerchant(), "tok_timeout");

        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            HttpResponse<String> resp = getEvents(paymentId);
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
        HttpResponse<String> resp = getEvents(UUID.randomUUID());
        assertEquals(404, resp.statusCode());
    }
}
