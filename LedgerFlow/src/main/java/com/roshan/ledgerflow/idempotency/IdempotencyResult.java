package com.roshan.ledgerflow.idempotency;

public record IdempotencyResult<T>(
        int statusCode,
        T body,
        boolean replayed
) {
}
