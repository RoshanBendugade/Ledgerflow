package com.roshan.LedgerFlow.payment.dto;

import com.roshan.LedgerFlow.payment.CaptureMethod;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;

import java.util.Map;
import java.util.UUID;

public record CreatePaymentRequest(
        @NotNull(message = "Merchant ID is required")
        UUID merchantId,

        @NotNull(message = "Amount is required")
        @Positive(message = "Amount must be greater than zero")
        Long amountMinor,

        @NotBlank(message = "Currency is required")
        @Pattern(
                regexp = "[A-Z]{3}",
                message = "Currency must be a three-letter uppercase code"
        )
        String currency,

        @NotNull(message = "Capture method is required")
        CaptureMethod captureMethod,

        String paymentMethodToken,

        String description,

        Map<String, Object> metadata
) {
}
