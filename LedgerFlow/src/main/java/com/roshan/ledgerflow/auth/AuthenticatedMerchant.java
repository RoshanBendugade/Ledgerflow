package com.roshan.ledgerflow.auth;

import java.util.UUID;

public record AuthenticatedMerchant(
        UUID merchantId,
        UUID apiKeyId,
        String mode
) {
}
