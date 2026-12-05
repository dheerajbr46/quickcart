package com.quickcart.messaging.kafka;

import java.util.UUID;

import org.springframework.stereotype.Component;

/** Lets tests in other packages drive {@link RecordingListener}, which is package-private. */
@Component
public class RecordingListenerAccess {

    public static final String FAIL_UNTIL_FIXED = RecordingListener.FAIL_UNTIL_FIXED;

    private static RecordingListener listener;

    RecordingListenerAccess(RecordingListener listener) {
        RecordingListenerAccess.listener = listener;
    }

    public static void setFixed(boolean fixed) {
        RecordingListener.fixed.set(fixed);
    }

    public static int applied(UUID eventId) {
        return listener.applied(eventId);
    }
}
