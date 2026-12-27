package com.roshan.ledgerflow.refund.dto;

import java.time.Instant;
import java.util.UUID;

public record RefundResponse(
        UUID id,
        UUID paymentIntentId,
        UUID merchantId,
        long amountMinor,
        String status,
        String reason,
        Instant createdAt,
        Instant updatedAt
) {
}
