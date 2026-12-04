package com.roshan.LedgerFlow.idempotency;

public record IdempotencyRecord(
        String requestMethod,
        String requestPath,
        String requestHash,
        String status,
        Integer responseStatus,
        String responseBody
) {
}