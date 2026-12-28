package com.roshan.ledgerflow.common;

import com.roshan.ledgerflow.exception.InvalidRequestException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

public record KeysetCursor(
        Instant createdAt,
        UUID id
) {
    private static final String SEPARATOR = "|";

    public String encode() {
        String raw = createdAt.toString() + SEPARATOR + id;
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    public static KeysetCursor decode(String token) {
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(token);
            String raw = new String(decoded, StandardCharsets.UTF_8);
            int sep = raw.indexOf(SEPARATOR);
            if (sep <= 0 || sep == raw.length() - 1) {
                throw new IllegalArgumentException("Malformed cursor format");
            }
            Instant createdAt = Instant.parse(raw.substring(0, sep));
            UUID id = UUID.fromString(raw.substring(sep + 1));
            return new KeysetCursor(createdAt, id);
        } catch (IllegalArgumentException | java.time.format.DateTimeParseException exception) {
            throw new InvalidRequestException("Invalid pagination cursor", exception);
        }
    }
}

