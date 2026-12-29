package com.roshan.ledgerflow.auth.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record CreateDevMerchantRequest(
        @NotBlank(message = "Merchant name is required")
        String name,

        @NotBlank(message = "Email is required")
        @Email(message = "Email must be valid")
        String email,

        String keyName,

        @Pattern(regexp = "TEST|LIVE", message = "Mode must be TEST or LIVE")
        String mode
) {
}
