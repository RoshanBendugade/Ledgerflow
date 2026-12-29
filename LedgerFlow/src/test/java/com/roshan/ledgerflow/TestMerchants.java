package com.roshan.ledgerflow;

import com.roshan.ledgerflow.auth.ApiKeyGenerator;
import com.roshan.ledgerflow.auth.GeneratedApiKey;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

public final class TestMerchants {

    public record SeededMerchant(UUID merchantId, String apiKey) {
        public String bearer() {
            return "Bearer " + apiKey;
        }
    }

    private TestMerchants() {
    }

    public static SeededMerchant create(
            JdbcTemplate jdbcTemplate,
            ApiKeyGenerator apiKeyGenerator,
            String label
    ) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO merchants (id, name, email) VALUES (?, ?, ?)",
                merchantId,
                "Test Merchant " + label,
                label + "-" + merchantId + "@example.com"
        );

        GeneratedApiKey generated = apiKeyGenerator.generate("TEST");
        jdbcTemplate.update(
                """
                INSERT INTO api_keys (id, merchant_id, name, mode, key_prefix, key_hash)
                VALUES (?, ?, 'Test Key', ?, ?, ?)
                """,
                UUID.randomUUID(),
                merchantId,
                generated.mode(),
                generated.prefix(),
                generated.secretHash()
        );

        return new SeededMerchant(merchantId, generated.fullKey());
    }
}
