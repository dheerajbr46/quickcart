package com.quickcart.order.domain;

public enum ReplyOutcome {
    /** The status changed (and commands may follow). */
    APPLIED,
    /** A known acknowledgement: recorded, nothing else to do. */
    ACK,
    /** A reply for an earlier step arrived after the saga moved on; compensating commands are sent. */
    LATE,
    /** Does not fit the current state and needs nothing: logged and counted, then ignored. */
    STALE,
    /** A timeout that only raises an alert (after pickup nothing is cancelled automatically). */
    ALERT,
    /** The deadline has not passed, or there is none. */
    NOT_DUE
}
