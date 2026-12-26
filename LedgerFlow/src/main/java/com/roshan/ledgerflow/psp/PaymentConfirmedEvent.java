package com.roshan.ledgerflow.psp;

import java.util.UUID;

public record PaymentConfirmedEvent(
        UUID paymentIntentId,
        String paymentMethodToken
) {
}
