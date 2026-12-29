package com.roshan.ledgerflow.auth.dto;

import java.util.UUID;

public record DevMerchantResponse(
        UUID merchantId,
        String name,
        String email,
        UUID apiKeyId,
        String keyPrefix,
        String mode,
        String apiKey
) {
}
