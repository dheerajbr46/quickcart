package com.quickcart.order.domain;

/** Undo actions tracked while CANCELLING; each is removed when its acknowledgement arrives. */
public enum Compensation {
    CANCEL_ASSIGNMENT, VOID_PAYMENT, RELEASE_STOCK
}
