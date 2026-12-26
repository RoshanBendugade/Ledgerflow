package com.roshan.ledgerflow;

import com.roshan.ledgerflow.idempotency.IdempotencyRecord;
import com.roshan.ledgerflow.idempotency.IdempotencyRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IdempotencyRepositoryIntegrationTest {

    @Autowired
    private IdempotencyRepository idempotencyRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID merchantId;

    @BeforeEach
    void setUp() {
        // Create a merchant because idempotency_keys references merchants.
        merchantId = jdbcTemplate.queryForObject(
                """
                INSERT INTO merchants (name, email)
                VALUES (?, ?)
                RETURNING id
                """,
                UUID.class,
                "Test Merchant",
                "test-" + UUID.randomUUID() + "@example.com"
        );
    }

    @AfterEach
    void cleanUp() {
        jdbcTemplate.update(
                "DELETE FROM idempotency_keys WHERE merchant_id = ?",
                merchantId
        );

        jdbcTemplate.update(
                "DELETE FROM merchants WHERE id = ?",
                merchantId
        );
    }

    @Test
    void shouldInsertNewIdempotencyKey() {
        int rowsInserted = idempotencyRepository.insertIfAbsent(
                merchantId,
                "key-001",
                "POST",
                "/v1/payment-intents",
                "hash-123"
        );

        assertEquals(1, rowsInserted);

        IdempotencyRecord record =
                idempotencyRepository.findByMerchantAndKey(
                        merchantId,
                        "key-001"
                );

        assertEquals("POST", record.requestMethod());
        assertEquals("/v1/payment-intents", record.requestPath());
        assertEquals("hash-123", record.requestHash());
        assertEquals("IN_PROGRESS", record.status());
    }

    @Test
    void shouldNotInsertDuplicateIdempotencyKey() {
        idempotencyRepository.insertIfAbsent(
                merchantId,
                "key-002",
                "POST",
                "/v1/payment-intents",
                "hash-123"
        );

        int rowsInserted = idempotencyRepository.insertIfAbsent(
                merchantId,
                "key-002",
                "POST",
                "/v1/payment-intents",
                "hash-123"
        );

        assertEquals(0, rowsInserted);
    }

    @Test
    void shouldCompleteIdempotencyRecordWithResponse() {
        idempotencyRepository.insertIfAbsent(
                merchantId,
                "key-003",
                "POST",
                "/v1/payment-intents",
                "hash-123"
        );

        String responseBody = """
                {"id":"123","status":"REQUIRES_CONFIRMATION"}
                """;

        int rowsUpdated = idempotencyRepository.complete(
                merchantId,
                "key-003",
                201,
                responseBody
        );

        assertEquals(1, rowsUpdated);

        IdempotencyRecord record =
                idempotencyRepository.findByMerchantAndKey(
                        merchantId,
                        "key-003"
                );

        assertEquals("COMPLETED", record.status());
        assertEquals(201, record.responseStatus());
        assertTrue(record.responseBody().contains("REQUIRES_CONFIRMATION"));
    }
}