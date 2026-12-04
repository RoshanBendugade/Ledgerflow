package com.roshan.LedgerFlow.idempotency;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RequestHashUtilTest {

    @Test
    void shouldGenerateSha256Hash() {

        String requestBody = "{\"amountMinor\":50000}";

        String hash = RequestHashUtil.sha256(requestBody);

        assertNotNull(hash);
        assertEquals(64, hash.length());
    }

    @Test
    void shouldGenerateSameHashForSameInput() {

        String requestBody = "{\"amountMinor\":50000}";

        String firstHash = RequestHashUtil.sha256(requestBody);
        String secondHash = RequestHashUtil.sha256(requestBody);

        assertEquals(firstHash, secondHash);
    }

    @Test
    void shouldGenerateDifferentHashForDifferentInput() {

        String firstRequest = "{\"amountMinor\":50000}";
        String secondRequest = "{\"amountMinor\":80000}";

        String firstHash = RequestHashUtil.sha256(firstRequest);
        String secondHash = RequestHashUtil.sha256(secondRequest);

        assertNotEquals(firstHash, secondHash);
    }
}