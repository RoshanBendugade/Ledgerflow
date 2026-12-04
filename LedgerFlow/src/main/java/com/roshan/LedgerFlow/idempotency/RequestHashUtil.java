package com.roshan.LedgerFlow.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public final class RequestHashUtil {

    // Utility classes should not be instantiated.
    private RequestHashUtil() {
    }

    public static String sha256(String requestBody) {

        try {
            // Create SHA-256 message digest
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            // Convert request body into bytes and calculate hash
            byte[] hashBytes = digest.digest(
                    requestBody.getBytes(StandardCharsets.UTF_8)
            );

            // Convert hash bytes into hexadecimal string
            return HexFormat.of().formatHex(hashBytes);

        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", exception);
        }
    }
}