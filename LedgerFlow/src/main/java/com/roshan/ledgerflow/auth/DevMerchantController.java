package com.roshan.ledgerflow.auth;

import com.roshan.ledgerflow.auth.dto.CreateDevMerchantRequest;
import com.roshan.ledgerflow.auth.dto.DevMerchantResponse;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@Profile("dev")
@RestController
@RequestMapping("/dev/merchants")
public class DevMerchantController {

    private final JdbcTemplate jdbcTemplate;
    private final ApiKeyGenerator apiKeyGenerator;

    public DevMerchantController(
            JdbcTemplate jdbcTemplate,
            ApiKeyGenerator apiKeyGenerator
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.apiKeyGenerator = apiKeyGenerator;
    }

    @PostMapping
    @Transactional
    public ResponseEntity<DevMerchantResponse> createMerchant(
            @Valid @RequestBody CreateDevMerchantRequest request
    ) {
        UUID merchantId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO merchants (id, name, email)
                VALUES (?, ?, ?)
                """,
                merchantId,
                request.name(),
                request.email()
        );

        GeneratedApiKey generated = apiKeyGenerator.generate(request.mode());
        String keyName = (request.keyName() == null || request.keyName().isBlank())
                ? "Default key"
                : request.keyName().trim();

        UUID apiKeyId = UUID.randomUUID();
        jdbcTemplate.update(
                """
                INSERT INTO api_keys (id, merchant_id, name, mode, key_prefix, key_hash)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                apiKeyId,
                merchantId,
                keyName,
                generated.mode(),
                generated.prefix(),
                generated.secretHash()
        );

        DevMerchantResponse response = new DevMerchantResponse(
                merchantId,
                request.name(),
                request.email(),
                apiKeyId,
                generated.prefix(),
                generated.mode(),
                generated.fullKey()
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }
}
