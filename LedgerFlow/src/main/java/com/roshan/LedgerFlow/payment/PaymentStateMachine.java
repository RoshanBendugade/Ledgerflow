package com.roshan.LedgerFlow.payment;

import java.util.Map;
import java.util.Set;

public class PaymentStateMachine {

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED_TRANSITIONS =
            Map.of(
                    PaymentStatus.REQUIRES_CONFIRMATION,
                    Set.of(
                            PaymentStatus.PROCESSING,
                            PaymentStatus.CANCELED
                    ),
                    PaymentStatus.PROCESSING,
                    Set.of(
                            PaymentStatus.SUCCEEDED,
                            PaymentStatus.REQUIRES_CAPTURE,
                            PaymentStatus.FAILED
                    ),
                    PaymentStatus.REQUIRES_CAPTURE,
                    Set.of(
                            PaymentStatus.SUCCEEDED,
                            PaymentStatus.CANCELED
                    ),
                    PaymentStatus.SUCCEEDED,
                    Set.of(),
                    PaymentStatus.FAILED,
                    Set.of(),
                    PaymentStatus.CANCELED,
                    Set.of()
            );

    public PaymentStatus transition(
            PaymentStatus currentStatus,
            PaymentStatus nextStatus
    ) {
        if (currentStatus == null || nextStatus == null) {
            throw new IllegalArgumentException(
                    "Payment statuses cannot be null"
            );
        }

        Set<PaymentStatus> allowedStatuses =
                ALLOWED_TRANSITIONS.get(currentStatus);

        if (!allowedStatuses.contains(nextStatus)) {
            throw new InvalidStateTransitionException(
                    "Invalid payment transition: "
                            + currentStatus
                            + " -> "
                            + nextStatus
            );
        }

        return nextStatus;
    }
}
