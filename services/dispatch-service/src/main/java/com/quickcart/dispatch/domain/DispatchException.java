package com.quickcart.dispatch.domain;

/** A rider action that does not fit the current state (409) or the rider (403). */
public class DispatchException extends RuntimeException {

    public enum Kind {
        NOT_FOUND, FORBIDDEN, CONFLICT
    }

    private final Kind kind;
    private final String code;

    public DispatchException(Kind kind, String code, String message) {
        super(message);
        this.kind = kind;
        this.code = code;
    }

    public Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }
}
