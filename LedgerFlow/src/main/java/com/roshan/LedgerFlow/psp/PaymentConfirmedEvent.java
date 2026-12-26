package com.roshan.LedgerFlow.psp;

import java.util.UUID;

public record PaymentConfirmedEvent(
        UUID paymentIntentId,
        String paymentMethodToken
) {
}
