package com.quickcart.messaging.kafka.dlt;

/** A dead-letter admin request that cannot be done; carries the HTTP status and problem code to answer with. */
public class DeadLetterException extends RuntimeException {

    private final int status;
    private final String code;

    DeadLetterException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
