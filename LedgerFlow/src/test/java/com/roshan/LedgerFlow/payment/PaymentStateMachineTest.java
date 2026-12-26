package com.roshan.LedgerFlow.payment;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class PaymentStateMachineTest {

    private static final Map<PaymentStatus, Set<PaymentStatus>> EXPECTED_ALLOWED =
            Map.of(
                    PaymentStatus.REQUIRES_CONFIRMATION,
                    Set.of(PaymentStatus.PROCESSING, PaymentStatus.CANCELED),
                    PaymentStatus.PROCESSING,
                    Set.of(
                            PaymentStatus.SUCCEEDED,
                            PaymentStatus.REQUIRES_CAPTURE,
                            PaymentStatus.FAILED
                    ),
                    PaymentStatus.REQUIRES_CAPTURE,
                    Set.of(PaymentStatus.SUCCEEDED, PaymentStatus.CANCELED),
                    PaymentStatus.SUCCEEDED, Set.of(),
                    PaymentStatus.FAILED, Set.of(),
                    PaymentStatus.CANCELED, Set.of()
            );

    private PaymentStateMachine stateMachine;

    @BeforeEach
    void setUp() {
        stateMachine = new PaymentStateMachine();
    }

    static Stream<Arguments> all36Transitions() {
        return Arrays.stream(PaymentStatus.values())
                .flatMap(from -> Arrays.stream(PaymentStatus.values())
                        .map(to -> Arguments.of(
                                from,
                                to,
                                EXPECTED_ALLOWED.get(from).contains(to)
                        )));
    }

    @ParameterizedTest(name = "{0} -> {1} (allowed={2})")
    @MethodSource("all36Transitions")
    void shouldEnforceAll36Transitions(
            PaymentStatus from,
            PaymentStatus to,
            boolean expectedAllowed
    ) {
        if (expectedAllowed) {
            assertEquals(to, stateMachine.transition(from, to));
        } else {
            assertThrows(
                    InvalidStateTransitionException.class,
                    () -> stateMachine.transition(from, to)
            );
        }
    }

    @Test
    void shouldRejectNullStatus() {
        assertThrows(
                IllegalArgumentException.class,
                () -> stateMachine.transition(null, PaymentStatus.PROCESSING)
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> stateMachine.transition(PaymentStatus.PROCESSING, null)
        );
    }
}
