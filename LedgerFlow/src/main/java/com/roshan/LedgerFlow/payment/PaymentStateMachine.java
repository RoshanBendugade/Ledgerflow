
package com.roshan.LedgerFlow.payment;

import java.util.Map;
import java.util.Set;

public class PaymentStateMachine {

    // Defines every allowed transition in our payment lifecycle.
    // Map key   = current status
    // Map value = statuses that can follow it.
    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED_TRANSITIONS =
            Map.of(

                    // A newly created payment can start processing
                    // or be canceled before processing.
                    PaymentStatus.REQUIRES_CONFIRMATION,
                    Set.of(
                            PaymentStatus.PROCESSING,
                            PaymentStatus.CANCELED
                    ),

                    // A processing payment can:
                    // 1. Complete successfully (automatic capture).
                    // 2. Wait for manual capture.
                    // 3. Fail.
                    PaymentStatus.PROCESSING,
                    Set.of(
                            PaymentStatus.SUCCEEDED,
                            PaymentStatus.REQUIRES_CAPTURE,
                            PaymentStatus.FAILED
                    ),

                    // An authorized payment can be captured
                    // or canceled before capture.
                    PaymentStatus.REQUIRES_CAPTURE,
                    Set.of(
                            PaymentStatus.SUCCEEDED,
                            PaymentStatus.CANCELED
                    ),

                    // These are terminal states.
                    // They intentionally have no outgoing transitions.
                    PaymentStatus.SUCCEEDED,
                    Set.of(),

                    PaymentStatus.FAILED,
                    Set.of(),

                    PaymentStatus.CANCELED,
                    Set.of()
            );

    // Attempts to move a payment from its current status
    // to the requested next status.
    public PaymentStatus transition(
            PaymentStatus currentStatus,
            PaymentStatus nextStatus
    ) {

        // Prevent null values from entering our business logic.
        if (currentStatus == null || nextStatus == null) {
            throw new IllegalArgumentException(
                    "Payment statuses cannot be null"
            );
        }

        // Get all statuses that are allowed after the current status.
        Set<PaymentStatus> allowedStatuses =
                ALLOWED_TRANSITIONS.get(currentStatus);

        // Check whether the requested transition is allowed.
        if (!allowedStatuses.contains(nextStatus)) {

            // Reject invalid state changes.
            throw new IllegalStateException(
                    "Invalid payment transition: "
                            + currentStatus
                            + " -> "
                            + nextStatus
            );
        }

        // Return the new status if the transition is valid.
        return nextStatus;
    }
}
