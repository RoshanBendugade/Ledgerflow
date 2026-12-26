
package com.roshan.ledgerflow.money;

import java.util.Objects;

public record Money(long paise) {

    public Money add(Money other) {
        Objects.requireNonNull(other);
        return new Money(Math.addExact(this.paise, other.paise));
    }

    public Money subtract(Money other) {
        Objects.requireNonNull(other);
        return new Money(Math.subtractExact(this.paise, other.paise));
    }

    public boolean isPositive() {
        return paise > 0;
    }

    public boolean isZero() {
        return paise == 0;
    }

    public static Money ofPaise(long paise) {
        return new Money(paise);
    }

    public static Money ofRupees(long rupees) {
        return new Money(Math.multiplyExact(rupees, 100));
    }
}
