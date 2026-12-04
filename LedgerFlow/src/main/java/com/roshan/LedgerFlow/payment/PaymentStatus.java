
package com.roshan.LedgerFlow.payment;

// Enum defines all possible states of a payment.
// A payment must always have one of these statuses.
public enum PaymentStatus {

    // Payment is created but awaiting confirmation.
    REQUIRES_CONFIRMATION,

    // Payment is currently being processed.
    PROCESSING,

    // Payment is authorized but money has not yet been captured.
    REQUIRES_CAPTURE,

    // Payment has completed successfully.
    SUCCEEDED,

    // Payment processing has failed.
    FAILED,

    // Payment has been canceled.
    CANCELED
}
