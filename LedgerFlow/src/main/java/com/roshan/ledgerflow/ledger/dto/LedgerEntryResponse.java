package com.roshan.ledgerflow.ledger.dto;

import java.time.Instant;
import java.util.UUID;

public record LedgerEntryResponse(
        long id,
        UUID transactionId,
        String transactionType,
        String postingKey,
        UUID paymentIntentId,
        UUID refundId,
        String direction,
        long amountMinor,
        String currency,
        Instant createdAt
) {
}
