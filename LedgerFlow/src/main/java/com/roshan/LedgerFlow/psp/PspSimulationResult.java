package com.roshan.LedgerFlow.psp;

public record PspSimulationResult(
        String pspReference,
        PspOutcome outcome,
        String failureCode
) {
}
