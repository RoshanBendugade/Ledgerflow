package com.roshan.ledgerflow.idempotency;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.UUID;

@Repository
public class IdempotencyRepository {

    private final JdbcTemplate jdbcTemplate;

    public IdempotencyRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // Try to insert a new idempotency key.
    // Returns 1 if inserted, 0 if the key already exists.
    public int insertIfAbsent(
            UUID merchantId,
            String idempotencyKey,
            String requestMethod,
            String requestPath,
            String requestHash
    ) {
        String sql = """
                INSERT INTO idempotency_keys (
                    merchant_id,
                    idem_key,
                    request_method,
                    request_path,
                    request_hash
                )
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (merchant_id, idem_key) DO NOTHING
                """;

        return jdbcTemplate.update(
                sql,
                merchantId,
                idempotencyKey,
                requestMethod,
                requestPath,
                requestHash
        );
    }

    // Retrieve an existing idempotency record.
    public IdempotencyRecord findByMerchantAndKey(
            UUID merchantId,
            String idempotencyKey
    ) {
        String sql = """
                SELECT
                    request_method,
                    request_path,
                    request_hash,
                    status,
                    response_status,
                    response_body::text AS response_body
                FROM idempotency_keys
                WHERE merchant_id = ?
                  AND idem_key = ?
                """;

        return jdbcTemplate.queryForObject(
                sql,
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getString("request_method"),
                        rs.getString("request_path"),
                        rs.getString("request_hash"),
                        rs.getString("status"),
                        (Integer) rs.getObject("response_status"),
                        rs.getString("response_body")
                ),
                merchantId,
                idempotencyKey
        );
    }

    // Save the original HTTP response after successful processing.
    public int complete(
            UUID merchantId,
            String idempotencyKey,
            int responseStatus,
            String responseBody
    ) {
        String sql = """
                UPDATE idempotency_keys
                SET status = 'COMPLETED',
                    response_status = ?,
                    response_body = ?::jsonb
                WHERE merchant_id = ?
                  AND idem_key = ?
                  AND status = 'IN_PROGRESS'
                """;

        return jdbcTemplate.update(
                sql,
                responseStatus,
                responseBody,
                merchantId,
                idempotencyKey
        );
    }
}