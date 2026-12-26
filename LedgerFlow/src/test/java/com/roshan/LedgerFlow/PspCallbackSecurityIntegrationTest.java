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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "psp.callback.secret=test-psp-callback-secret"
)
@Import(TestcontainersConfiguration.class)
class PspCallbackSecurityIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private PspSignatureVerifier signatureVerifier;

    @Autowired
    private PaymentIntentRepository paymentIntentRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private PaymentIntent createProcessingPayment() {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Callback Security Merchant",
                "sec-" + merchantId + "@example.com"
        );

        PaymentIntent payment = new PaymentIntent(
                merchantId,
                Money.ofPaise(50000),
                "INR",
                CaptureMethod.AUTOMATIC,
                "Callback security test"
        );
        payment.transitionTo(PaymentStatus.PROCESSING);
        return paymentIntentRepository.saveAndFlush(payment);
    }

    private String callbackBody(UUID paymentIntentId) {
        return """
                {
                    "paymentIntentId": "%s",
                    "pspReference": "psp_sec_%s",
                    "outcome": "AUTHORIZED"
                }
                """.formatted(paymentIntentId, UUID.randomUUID());
    }

    @Test
    void shouldReturn401WhenSignatureIsMissing() throws Exception {
        PaymentIntent payment = createProcessingPayment();
        String body = callbackBody(payment.getId());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
        PaymentIntent unchanged = paymentIntentRepository.findById(payment.getId()).orElseThrow();
        assertEquals(PaymentStatus.PROCESSING, unchanged.getStatus());
    }

    @Test
    void shouldReturn401WhenSignatureIsWrong() throws Exception {
        PaymentIntent payment = createProcessingPayment();
        String body = callbackBody(payment.getId());

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                .header("Content-Type", "application/json")
                .header("X-PSP-Signature", "deadbeef")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
        PaymentIntent unchanged = paymentIntentRepository.findById(payment.getId()).orElseThrow();
        assertEquals(PaymentStatus.PROCESSING, unchanged.getStatus());
    }

    @Test
    void shouldReturn200WhenSignatureIsValid() throws Exception {
        PaymentIntent payment = createProcessingPayment();
        String body = callbackBody(payment.getId());
        String signature = signatureVerifier.sign(body.getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                .header("Content-Type", "application/json")
                .header("X-PSP-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"SUCCEEDED\""));
    }
}
