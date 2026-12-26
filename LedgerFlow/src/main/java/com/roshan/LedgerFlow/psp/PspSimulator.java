package com.roshan.LedgerFlow.psp;

import org.springframework.stereotype.Component;

import java.util.UUID;

@Component
public class PspSimulator {

    public PspSimulationResult simulate(String paymentMethodToken) {
        String pspReference = "psp_" + UUID.randomUUID();

        if (paymentMethodToken == null) {
            return new PspSimulationResult(
                    pspReference,
                    PspOutcome.DECLINED,
                    "missing_payment_token"
            );
        }

        return switch (paymentMethodToken) {
            case "tok_visa_success" -> new PspSimulationResult(
                    pspReference,
                    PspOutcome.AUTHORIZED,
                    null
            );
            case "tok_declined" -> new PspSimulationResult(
                    pspReference,
                    PspOutcome.DECLINED,
                    "card_declined"
            );
            case "tok_timeout" -> new PspSimulationResult(
                    pspReference,
                    PspOutcome.TIMEOUT,
                    "psp_timeout"
            );
            default -> new PspSimulationResult(
                    pspReference,
                    PspOutcome.DECLINED,
                    "invalid_payment_token"
            );
        };
    }
}
