package com.roshan.LedgerFlow.idempotency;

public record IdempotencyResult<T>(
        int statusCode,
        T body,
        boolean replayed
) {
}
