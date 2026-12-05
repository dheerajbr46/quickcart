package com.quickcart.payment.client;

/** The PSP did not deliver a settlement; nothing was compared or stored. */
public class SettlementUnavailableException extends RuntimeException {

    public SettlementUnavailableException(String message) {
        super(message);
    }
}
