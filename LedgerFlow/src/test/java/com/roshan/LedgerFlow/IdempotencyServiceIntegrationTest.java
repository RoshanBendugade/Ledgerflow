package com.roshan.LedgerFlow;

import com.roshan.LedgerFlow.idempotency.IdempotencyConflictException;
import com.roshan.LedgerFlow.idempotency.IdempotencyResult;
import com.roshan.LedgerFlow.idempotency.IdempotencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class IdempotencyServiceIntegrationTest {

    @Autowired
    private IdempotencyService idempotencyService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private UUID merchantId;

    @BeforeEach
    void setUp() {
        merchantId = jdbcTemplate.queryForObject(
                """
                INSERT INTO merchants (name, email)
                VALUES (?, ?)
                RETURNING id
                """,
                UUID.class,
                "Test Merchant",
                "service-" + UUID.randomUUID() + "@example.com"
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

    // Used as the response type for serialization and deserialization.
    public record TestResponse(String id, String status) {
    }

    @Test
    void shouldExecuteOperationOnlyOnceAndReplayResponse() {

        AtomicInteger executionCount = new AtomicInteger(0);

        Map<String, Object> request = Map.of(
                "amountMinor", 50000,
                "currency", "INR"
        );

        // First request: should execute the operation.
        IdempotencyResult<TestResponse> firstResult =
                idempotencyService.execute(
                        merchantId,
                        "service-key-001",
                        "POST",
                        "/v1/payment-intents",
                        request,
                        201,
                        TestResponse.class,
                        () -> {
                            executionCount.incrementAndGet();
                            return new TestResponse("pi_123", "CREATED");
                        }
                );

        // Second request: should replay the original response.
        IdempotencyResult<TestResponse> secondResult =
                idempotencyService.execute(
                        merchantId,
                        "service-key-001",
                        "POST",
                        "/v1/payment-intents",
                        request,
                        201,
                        TestResponse.class,
                        () -> {
                            executionCount.incrementAndGet();
                            return new TestResponse("pi_456", "CREATED");
                        }
                );

        assertEquals(1, executionCount.get());
        assertEquals(201, firstResult.statusCode());
        assertEquals(firstResult.body(), secondResult.body());
        assertEquals("pi_123", secondResult.body().id());
    }

    @Test
    void shouldRejectSameKeyWithDifferentRequest() {

        Map<String, Object> firstRequest = Map.of(
                "amountMinor", 50000
        );

        Map<String, Object> secondRequest = Map.of(
                "amountMinor", 80000
        );

        idempotencyService.execute(
                merchantId,
                "service-key-002",
                "POST",
                "/v1/payment-intents",
                firstRequest,
                201,
                TestResponse.class,
                () -> new TestResponse("pi_123", "CREATED")
        );

        assertThrows(
                IdempotencyConflictException.class,
                () -> idempotencyService.execute(
                        merchantId,
                        "service-key-002",
                        "POST",
                        "/v1/payment-intents",
                        secondRequest,
                        201,
                        TestResponse.class,
                        () -> new TestResponse("pi_456", "CREATED")
                )
        );
    }
}