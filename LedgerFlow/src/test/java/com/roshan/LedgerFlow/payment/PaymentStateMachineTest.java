
package com.roshan.LedgerFlow.payment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PaymentStateMachineTest {

    private PaymentStateMachine stateMachine;

    // Create a fresh state machine before each test.
    @BeforeEach
    void setUp() {
        stateMachine = new PaymentStateMachine();
    }

    // Test 1: A payment should be allowed to start processing.
    @Test
    void shouldAllowConfirmationToProcessing() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.REQUIRES_CONFIRMATION,
                PaymentStatus.PROCESSING
        );

        assertEquals(PaymentStatus.PROCESSING, result);
    }

    // Test 2: A payment should be allowed to succeed after processing.
    @Test
    void shouldAllowProcessingToSucceeded() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.PROCESSING,
                PaymentStatus.SUCCEEDED
        );

        assertEquals(PaymentStatus.SUCCEEDED, result);
    }

    // Test 3: Manual capture should be supported.
    @Test
    void shouldAllowProcessingToRequiresCapture() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.PROCESSING,
                PaymentStatus.REQUIRES_CAPTURE
        );

        assertEquals(PaymentStatus.REQUIRES_CAPTURE, result);
    }

    // Test 4: An authorized payment should be allowed to complete capture.
    @Test
    void shouldAllowCaptureToSucceeded() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.REQUIRES_CAPTURE,
                PaymentStatus.SUCCEEDED
        );

        assertEquals(PaymentStatus.SUCCEEDED, result);
    }

    // Test 5: Processing is allowed to fail.
    @Test
    void shouldAllowProcessingToFailed() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.PROCESSING,
                PaymentStatus.FAILED
        );

        assertEquals(PaymentStatus.FAILED, result);
    }

    // Test 6: A payment awaiting confirmation can be canceled.
    @Test
    void shouldAllowConfirmationToCanceled() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.REQUIRES_CONFIRMATION,
                PaymentStatus.CANCELED
        );

        assertEquals(PaymentStatus.CANCELED, result);
    }

    // Test 7: A payment awaiting capture can be canceled.
    @Test
    void shouldAllowRequiresCaptureToCanceled() {

        PaymentStatus result = stateMachine.transition(
                PaymentStatus.REQUIRES_CAPTURE,
                PaymentStatus.CANCELED
        );

        assertEquals(PaymentStatus.CANCELED, result);
    }

    // Test 8: A payment cannot jump directly to success.
    @Test
    void shouldRejectConfirmationDirectlyToSucceeded() {

        assertThrows(
                IllegalStateException.class,
                () -> stateMachine.transition(
                        PaymentStatus.REQUIRES_CONFIRMATION,
                        PaymentStatus.SUCCEEDED
                )
        );
    }

    // Test 9: A successful payment cannot be moved back to processing.
    @Test
    void shouldRejectTransitionFromSucceeded() {

        assertThrows(
                IllegalStateException.class,
                () -> stateMachine.transition(
                        PaymentStatus.SUCCEEDED,
                        PaymentStatus.PROCESSING
                )
        );
    }

    // Test 10: A failed payment cannot be changed to successful.
    @Test
    void shouldRejectTransitionFromFailed() {

        assertThrows(
                IllegalStateException.class,
                () -> stateMachine.transition(
                        PaymentStatus.FAILED,
                        PaymentStatus.SUCCEEDED
                )
        );
    }

    // Test 11: Null statuses should be rejected.
    @Test
    void shouldRejectNullStatus() {

        assertThrows(
                IllegalArgumentException.class,
                () -> stateMachine.transition(
                        null,
                        PaymentStatus.PROCESSING
                )
        );
    }
}
