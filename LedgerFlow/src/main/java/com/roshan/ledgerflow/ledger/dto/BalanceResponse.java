package com.roshan.ledgerflow.ledger.dto;

import java.util.UUID;

public record BalanceResponse(
        UUID merchantId,
        String currency,
        long availableMinor
) {
}
