package com.quickcart.order.domain;

/** What the saga is waiting for. Each waiting step has a deadline (see SagaTimeouts). */
public enum SagaStep {
    RESERVE_STOCK, AUTHORIZE_PAYMENT, ASSIGN_RIDER, AWAIT_PICKUP, AWAIT_DELIVERY, COMPENSATING, DONE
}
