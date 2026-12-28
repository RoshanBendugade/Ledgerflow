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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
class LedgerReadIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private LedgerService ledgerService;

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
                "Ledger Read Merchant",
                "lread-" + merchantId + "@example.com"
        );
        return merchantId;
    }

    private PaymentIntent capturePayment(UUID merchantId, long amountPaise) {
        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(amountPaise),
                "INR",
                CaptureMethod.AUTOMATIC,
                "tok_visa_success",
                "Ledger read test",
                null
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        payment.markSucceeded();
        PaymentIntent saved = paymentIntentRepository.saveAndFlush(payment);
        ledgerService.postPaymentCapture(saved);
        return saved;
    }

    private HttpResponse<String> get(String pathAndQuery) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + pathAndQuery))
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldReturnZeroBalanceAndEmptyEntriesForNewMerchant() throws Exception {
        UUID merchantId = createMerchant();

        HttpResponse<String> bal = get("/v1/balance?merchantId=" + merchantId);
        assertEquals(200, bal.statusCode(), bal.body());
        JsonNode balJson = objectMapper.readTree(bal.body());
        assertEquals(0L, balJson.get("availableMinor").asLong());

        HttpResponse<String> entries = get("/v1/ledger/entries?merchantId=" + merchantId);
        assertEquals(200, entries.statusCode(), entries.body());
        JsonNode entriesJson = objectMapper.readTree(entries.body());
        assertEquals(0, entriesJson.get("data").size());
        assertFalse(entriesJson.get("hasMore").asBoolean());
    }

    @Test
    void shouldReturn404ForUnknownMerchant() throws Exception {
        HttpResponse<String> response = get("/v1/balance?merchantId=" + UUID.randomUUID());
        assertEquals(404, response.statusCode());
    }

    @Test
    void shouldReturnAccurateBalanceAndPaginateEntriesByIdDesc() throws Exception {
        UUID merchantId = createMerchant();
        PaymentIntent p1 = capturePayment(merchantId, 50000);
        capturePayment(merchantId, 50000);

        // Post one refund via HTTP endpoint -> 49000 + 49000 - 20000 = 78000.
        HttpRequest refundReq = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/refunds"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "lread-refund-" + UUID.randomUUID())
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {
                            "paymentIntentId": "%s",
                            "amountMinor": 20000,
                            "reason": "ledger_read_test"
                        }
                        """.formatted(p1.getId())))
                .build();
        HttpResponse<String> refundResp = httpClient.send(refundReq, HttpResponse.BodyHandlers.ofString());
        assertEquals(201, refundResp.statusCode(), refundResp.body());

        HttpResponse<String> bal = get("/v1/balance?merchantId=" + merchantId);
        assertEquals(200, bal.statusCode(), bal.body());
        assertEquals(78000L, objectMapper.readTree(bal.body()).get("availableMinor").asLong());

        // Paginate across all 3 merchant entries (2 captures + 1 refund) with limit=1.
        List<Long> ids = new ArrayList<>();
        String cursor = null;
        do {
            String url = "/v1/ledger/entries?merchantId=" + merchantId + "&limit=1"
                    + (cursor != null ? "&cursor=" + cursor : "");
            HttpResponse<String> resp = get(url);
            assertEquals(200, resp.statusCode(), resp.body());

            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode data = root.get("data");
            assertEquals(1, data.size());
            ids.add(data.get(0).get("id").asLong());

            boolean hasMore = root.get("hasMore").asBoolean();
            cursor = hasMore ? root.get("nextCursor").asString() : null;
        } while (cursor != null);

        assertEquals(3, ids.size());
        assertEquals(3, new HashSet<>(ids).size());
        assertTrue(ids.get(0) > ids.get(1) && ids.get(1) > ids.get(2), "Expected strict id DESC order");
    }

    @Test
    void shouldRejectInvalidLedgerCursor() throws Exception {
        UUID merchantId = createMerchant();
        HttpResponse<String> response = get("/v1/ledger/entries?merchantId=" + merchantId + "&cursor=invalid!!!");
        assertEquals(400, response.statusCode());
    }
}
