package com.quickcart.mockpsp.domain;

public class IllegalPspStateException extends RuntimeException {

    public IllegalPspStateException(String message) {
        super(message);
    }
}
