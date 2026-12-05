package com.quickcart.dispatch.domain;

public enum AssignmentStatus {
    SEARCHING, OFFERED, ASSIGNED, PICKED_UP, DELIVERED, FAILED, CANCELLED;

    public boolean isTerminal() {
        return this == DELIVERED || this == FAILED || this == CANCELLED;
    }
}
