package com.quickcart.contracts;

/** The message type is not in {@link EventTypes}. Retrying cannot help, so consumers should dead-letter it. */
public class UnknownEventTypeException extends RuntimeException {

    public UnknownEventTypeException(String eventType) {
        super("Unknown event type: " + eventType);
    }
}
