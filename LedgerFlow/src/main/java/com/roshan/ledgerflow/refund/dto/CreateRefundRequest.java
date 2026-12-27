package com.roshan.ledgerflow.refund.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.util.UUID;

public record CreateRefundRequest(
        @NotNull(message = "Payment intent ID is required")
        UUID paymentIntentId,

        @Positive(message = "Refund amount must be greater than zero")
        Long amountMinor,

        String reason
) {
}
