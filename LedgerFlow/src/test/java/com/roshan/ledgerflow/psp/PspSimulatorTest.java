package com.roshan.ledgerflow.psp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PspSimulatorTest {

    private final PspSimulator simulator = new PspSimulator();

    @Test
    void shouldAuthorizeVisaSuccessToken() {
        PspSimulationResult result = simulator.simulate("tok_visa_success");

        assertEquals(PspOutcome.AUTHORIZED, result.outcome());
        assertNull(result.failureCode());
        assertTrue(result.pspReference().startsWith("psp_"));
    }

    @Test
    void shouldDeclineDeclinedToken() {
        PspSimulationResult result = simulator.simulate("tok_declined");

        assertEquals(PspOutcome.DECLINED, result.outcome());
        assertEquals("card_declined", result.failureCode());
    }

    @Test
    void shouldTimeoutTimeoutToken() {
        PspSimulationResult result = simulator.simulate("tok_timeout");

        assertEquals(PspOutcome.TIMEOUT, result.outcome());
        assertEquals("psp_timeout", result.failureCode());
    }
}
