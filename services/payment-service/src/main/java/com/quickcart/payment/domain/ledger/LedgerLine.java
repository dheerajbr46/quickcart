package com.quickcart.payment.domain.ledger;

import java.util.Objects;

public record LedgerLine(String accountCode, Direction direction, long amountMinor) {

    public LedgerLine {
        Objects.requireNonNull(accountCode);
        Objects.requireNonNull(direction);
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("Ledger amounts are positive; the direction carries the sign: " + amountMinor);
        }
    }
}
