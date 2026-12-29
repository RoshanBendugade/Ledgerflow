package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
import com.roshan.ledgerflow.auth.GeneratedApiKey;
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
import java.sql.Timestamp;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class ApiKeyAuthFilterIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApiKeyGenerator apiKeyGenerator;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    private record SeededKey(UUID merchantId, UUID apiKeyId, String fullKey) {}

    private SeededKey seedMerchantWithKey(boolean revoked) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Auth Filter Merchant",
                "auth-" + merchantId + "@example.com"
        );

        GeneratedApiKey generated = apiKeyGenerator.generate("TEST");
        UUID keyId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO api_keys (id, merchant_id, name, mode, key_prefix, key_hash, revoked_at)
                VALUES (?, ?, 'Test Key', ?, ?, ?, ?)
                """,
                keyId,
                merchantId,
                generated.mode(),
                generated.prefix(),
                generated.secretHash(),
                revoked ? new Timestamp(System.currentTimeMillis()) : null
        );
        return new SeededKey(merchantId, keyId, generated.fullKey());
    }

    private HttpResponse<String> getBalance(UUID merchantId, String authHeader) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/v1/balance?merchantId=" + merchantId))
                .GET();
        if (authHeader != null) {
            builder.header("Authorization", authHeader);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void shouldRejectMissingWrongAndRevokedKeysWith401() throws Exception {
        SeededKey active = seedMerchantWithKey(false);
        SeededKey revoked = seedMerchantWithKey(true);

        HttpResponse<String> missing = getBalance(active.merchantId(), null);
        assertEquals(401, missing.statusCode());
        assertTrue(missing.body().contains("\"status\":401"));

        String wrongKey = active.fullKey().substring(0, active.fullKey().length() - 4) + "0000";
        HttpResponse<String> wrong = getBalance(active.merchantId(), "Bearer " + wrongKey);
        assertEquals(401, wrong.statusCode());

        HttpResponse<String> rev = getBalance(revoked.merchantId(), "Bearer " + revoked.fullKey());
        assertEquals(401, rev.statusCode());
    }

    @Test
    void shouldAllowValidKeyAndThrottleLastUsedAt() throws Exception {
        SeededKey active = seedMerchantWithKey(false);

        HttpResponse<String> first = getBalance(active.merchantId(), "Bearer " + active.fullKey());
        assertEquals(200, first.statusCode(), first.body());

        Timestamp firstUsed = jdbcTemplate.queryForObject(
                "SELECT last_used_at FROM api_keys WHERE id = ?",
                Timestamp.class,
                active.apiKeyId()
        );
        assertNotNull(firstUsed);

        // Immediate second request should not rewrite last_used_at.
        HttpResponse<String> second = getBalance(active.merchantId(), "Bearer " + active.fullKey());
        assertEquals(200, second.statusCode(), second.body());

        Timestamp secondUsed = jdbcTemplate.queryForObject(
                "SELECT last_used_at FROM api_keys WHERE id = ?",
                Timestamp.class,
                active.apiKeyId()
        );
        assertEquals(firstUsed, secondUsed);
    }

    @Test
    void shouldExcludeHealthAndInternalCallbacks() throws Exception {
        HttpResponse<String> health = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/actuator/health"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(200, health.statusCode());

        // Unsigned callback should hit HMAC 401 ("Invalid or missing PSP signature"), not API-key 401.
        HttpResponse<String> cb = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/internal/psp/callbacks"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );
        assertEquals(401, cb.statusCode());
        assertTrue(cb.body().contains("PSP signature"));
    }
}
