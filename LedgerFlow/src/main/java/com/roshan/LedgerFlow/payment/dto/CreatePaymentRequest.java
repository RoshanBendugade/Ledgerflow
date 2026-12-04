
package com.roshan.LedgerFlow.payment.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import java.util.UUID;

// Defines and validates the incoming API request.
public record CreatePaymentRequest(

        // Every payment must belong to a merchant.
        @NotNull(message = "Merchant ID is required")
        UUID merchantId,

        // Amount is represented in paise, not rupees.
        @NotNull(message = "Amount is required")
        @Positive(message = "Amount must be greater than zero")
        Long amountMinor,

        // Currency must contain exactly three uppercase letters.
        @NotBlank(message = "Currency is required")
        @Pattern(
                regexp = "[A-Z]{3}",
                message = "Currency must be a three-letter uppercase code"
        )
        String currency,

        // Only AUTOMATIC or MANUAL capture is allowed.
        @NotBlank(message = "Capture method is required")
        @Pattern(
                regexp = "AUTOMATIC|MANUAL",
                message = "Capture method must be AUTOMATIC or MANUAL"
        )
        String captureMethod,

        // Description is optional.
        String description

) {
}
