package com.quickcart.payment.domain.ledger;

public class UnbalancedJournalException extends RuntimeException {

    public UnbalancedJournalException(String message) {
        super(message);
    }
}
