package com.roshan.ledgerflow.psp;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class PspSignatureVerifier {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String DEFAULT_DEV_SECRET = "dev-psp-callback-secret-change-me";

    private final byte[] secretBytes;

    public PspSignatureVerifier(
            @Value("${psp.callback.secret}") String secret,
            Environment environment
    ) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("PSP callback secret must not be blank");
        }
        if (DEFAULT_DEV_SECRET.equals(secret) && !environment.acceptsProfiles(Profiles.of("dev"))) {
            throw new IllegalStateException(
                    "PSP_CALLBACK_SECRET must be set to a real secret outside the 'dev' profile"
            );
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
    }

    public String sign(byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALGORITHM));
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", exception);
        }
    }

    public boolean verify(byte[] rawBody, String providedSignature) {
        if (providedSignature == null || providedSignature.isBlank()) {
            return false;
        }

        byte[] expected = sign(rawBody).getBytes(StandardCharsets.UTF_8);
        byte[] actual = providedSignature.trim()
                .toLowerCase(Locale.ROOT)
                .getBytes(StandardCharsets.UTF_8);

        // Constant-time comparison to prevent timing side-channel attacks.
        return MessageDigest.isEqual(expected, actual);
    }
}
