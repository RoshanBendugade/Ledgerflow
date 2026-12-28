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
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.dispatch.enabled=false"
)
@Import(TestcontainersConfiguration.class)
class PaymentIntentListIntegrationTest {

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
                "List Test Merchant",
                "list-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private UUID insertPayment(UUID merchantId, String status, String isoCreatedAt) {
        UUID id = UUID.randomUUID();
        OffsetDateTime ts = OffsetDateTime.parse(isoCreatedAt);
        jdbcTemplate.update(
                """
                INSERT INTO payment_intents
                    (id, merchant_id, amount_minor, currency, status, capture_method, description, created_at, updated_at)
                VALUES (?, ?, 50000, 'INR', ?, 'AUTOMATIC', 'list test', ?, ?)
                """,
                id,
                merchantId,
                status,
                ts,
                ts
        );
        return id;
    }

    private HttpResponse<String> get(String pathAndQuery) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + pathAndQuery))
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldPaginateWithMicrosecondPrecisionWithoutSkipsOrDuplicates() throws Exception {
        UUID merchantId = createMerchant();
        // Same millisecond, distinct microseconds!
        UUID p1 = insertPayment(merchantId, "SUCCEEDED", "2026-12-29T10:00:00.123001Z");
        UUID p2 = insertPayment(merchantId, "SUCCEEDED", "2026-12-29T10:00:00.123002Z");
        UUID p3 = insertPayment(merchantId, "SUCCEEDED", "2026-12-29T10:00:00.123003Z");

        List<UUID> seen = new ArrayList<>();
        String cursor = null;
        int pages = 0;

        do {
            String url = "/v1/payment-intents?merchantId=" + merchantId + "&limit=1"
                    + (cursor != null ? "&cursor=" + cursor : "");
            HttpResponse<String> response = get(url);
            assertEquals(200, response.statusCode(), response.body());

            JsonNode root = objectMapper.readTree(response.body());
            JsonNode data = root.get("data");
            assertEquals(1, data.size());
            seen.add(UUID.fromString(data.get(0).get("id").asString()));

            boolean hasMore = root.get("hasMore").asBoolean();
            cursor = hasMore ? root.get("nextCursor").asString() : null;
            pages++;
        } while (cursor != null);

        assertEquals(3, pages);
        assertEquals(List.of(p3, p2, p1), seen);
        assertEquals(3, new HashSet<>(seen).size());
    }

    @Test
    void shouldFilterByStatusAndDateRange() throws Exception {
        UUID merchantId = createMerchant();
        UUID match = insertPayment(merchantId, "SUCCEEDED", "2026-12-20T12:00:00Z");
        insertPayment(merchantId, "FAILED", "2026-12-20T12:00:00Z");
        insertPayment(merchantId, "SUCCEEDED", "2026-12-10T12:00:00Z");
        insertPayment(merchantId, "SUCCEEDED", "2026-12-25T12:00:00Z");

        String url = "/v1/payment-intents?merchantId=" + merchantId
                + "&status=SUCCEEDED"
                + "&createdAfter=2026-12-15T00:00:00Z"
                + "&createdBefore=2026-12-22T00:00:00Z";

        HttpResponse<String> response = get(url);
        assertEquals(200, response.statusCode(), response.body());

        JsonNode root = objectMapper.readTree(response.body());
        assertEquals(1, root.get("data").size());
        assertEquals(match.toString(), root.get("data").get(0).get("id").asString());
        assertFalse(root.get("hasMore").asBoolean());
    }

    @Test
    void shouldRejectInvalidCursorAndOversizedLimit() throws Exception {
        UUID merchantId = createMerchant();

        HttpResponse<String> badCursor = get("/v1/payment-intents?merchantId=" + merchantId + "&cursor=not-valid");
        assertEquals(400, badCursor.statusCode());

        HttpResponse<String> badLimit = get("/v1/payment-intents?merchantId=" + merchantId + "&limit=101");
        assertEquals(400, badLimit.statusCode());
    }
}
