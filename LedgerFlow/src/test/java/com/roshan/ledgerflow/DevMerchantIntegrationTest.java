package com.roshan.ledgerflow;

import com.roshan.ledgerflow.idempotency.RequestHashUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@ActiveProfiles("dev")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
class DevMerchantIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void shouldCreateMerchantAndStoreOnlyHashedApiKey() throws Exception {
        String email = "dev-" + UUID.randomUUID() + "@example.com";
        String body = """
                {
                    "name": "Dev Merchant",
                    "email": "%s",
                    "keyName": "Primary Test Key",
                    "mode": "TEST"
                }
                """.formatted(email);

        HttpResponse<String> response = httpClient.send(
                HttpRequest.newBuilder()
                        .uri(URI.create("http://localhost:" + port + "/dev/merchants"))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString()
        );

        assertEquals(201, response.statusCode(), response.body());

        JsonNode json = objectMapper.readTree(response.body());
        String apiKey = json.get("apiKey").asString();
        String keyPrefix = json.get("keyPrefix").asString();
        UUID apiKeyId = UUID.fromString(json.get("apiKeyId").asString());

        assertTrue(apiKey.startsWith("lf_test_" + keyPrefix + "_"));

        String secretPart = apiKey.substring(apiKey.lastIndexOf('_') + 1);
        String storedHash = jdbcTemplate.queryForObject(
                "SELECT key_hash FROM api_keys WHERE id = ?",
                String.class,
                apiKeyId
        );

        assertNotEquals(secretPart, storedHash, "Plaintext secret must never be stored");
        assertEquals(RequestHashUtil.sha256(secretPart), storedHash);
    }
}
