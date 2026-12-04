
package com.roshan.LedgerFlow.money;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MoneyTest {

    @Test
    void shouldCreateMoneyInPaise() {
        Money money = Money.ofPaise(9999);

        assertEquals(9999, money.paise());
    }

    @Test
    void shouldConvertRupeesToPaise() {
        Money money = Money.ofRupees(100);

        assertEquals(10000, money.paise());
    }

    @Test
    void shouldAddMoney() {
        Money first = Money.ofPaise(5000);
        Money second = Money.ofPaise(3000);

        Money result = first.add(second);

        assertEquals(8000, result.paise());
    }

    @Test
    void shouldSubtractMoney() {
        Money first = Money.ofPaise(10000);
        Money second = Money.ofPaise(4000);

        Money result = first.subtract(second);

        assertEquals(6000, result.paise());
    }

    @Test
    void shouldIdentifyPositiveMoney() {
        Money money = Money.ofPaise(500);

        assertTrue(money.isPositive());
    }

    @Test
    void shouldIdentifyZeroMoney() {
        Money money = Money.ofPaise(0);

        assertTrue(money.isZero());
    }

    @Test
    void shouldRejectOverflowDuringAddition() {
        Money money = Money.ofPaise(Long.MAX_VALUE);

        assertThrows(
                ArithmeticException.class,
                () -> money.add(Money.ofPaise(1))
        );
    }
}
