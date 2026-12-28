package com.roshan.ledgerflow.payment.dto;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record PaymentEventResponse(
        long id,
        UUID paymentIntentId,
        String type,
        String fromStatus,
        String toStatus,
        Map<String, Object> data,
        Instant createdAt
) {
}
