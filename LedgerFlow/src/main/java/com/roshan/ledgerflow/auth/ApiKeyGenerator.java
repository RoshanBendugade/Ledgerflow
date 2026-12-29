package com.roshan.ledgerflow.auth;

import com.roshan.ledgerflow.idempotency.RequestHashUtil;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class ApiKeyGenerator {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    public GeneratedApiKey generate(String mode) {
        String normalizedMode = (mode == null || mode.isBlank())
                ? "TEST"
                : mode.trim().toUpperCase(Locale.ROOT);

        if (!"TEST".equals(normalizedMode) && !"LIVE".equals(normalizedMode)) {
            throw new IllegalArgumentException("Mode must be TEST or LIVE");
        }

        byte[] prefixBytes = new byte[4];
        byte[] secretBytes = new byte[32];
        SECURE_RANDOM.nextBytes(prefixBytes);
        SECURE_RANDOM.nextBytes(secretBytes);

        String prefix = HEX.formatHex(prefixBytes);
        String secret = HEX.formatHex(secretBytes);
        String fullKey = "lf_" + normalizedMode.toLowerCase(Locale.ROOT) + "_" + prefix + "_" + secret;
        String secretHash = RequestHashUtil.sha256(secret);

        return new GeneratedApiKey(fullKey, normalizedMode, prefix, secretHash);
    }
}
