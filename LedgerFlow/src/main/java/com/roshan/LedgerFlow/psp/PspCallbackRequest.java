package com.roshan.LedgerFlow.psp;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record PspCallbackRequest(
        @NotNull(message = "Payment intent ID is required")
        UUID paymentIntentId,

        @NotBlank(message = "PSP reference is required")
        String pspReference,

        @NotNull(message = "Outcome is required")
        PspOutcome outcome,

        String failureCode
) {
}
