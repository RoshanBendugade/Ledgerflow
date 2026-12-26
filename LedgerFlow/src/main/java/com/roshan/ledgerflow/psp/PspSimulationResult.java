package com.roshan.ledgerflow.psp;

public record PspSimulationResult(
        String pspReference,
        PspOutcome outcome,
        String failureCode
) {
}
