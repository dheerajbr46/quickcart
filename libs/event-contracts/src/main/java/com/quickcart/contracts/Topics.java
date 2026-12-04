package com.quickcart.contracts;

/** Kafka topic names. Order topics are keyed by orderId; {@link #RIDER_LOCATIONS} by riderId. */
public final class Topics {

    public static final String INVENTORY_COMMANDS = "inventory.commands";
    public static final String INVENTORY_EVENTS = "inventory.events";
    public static final String PAYMENT_COMMANDS = "payment.commands";
    public static final String PAYMENT_EVENTS = "payment.events";
    public static final String DISPATCH_COMMANDS = "dispatch.commands";
    public static final String DISPATCH_EVENTS = "dispatch.events";
    public static final String ORDER_EVENTS = "order.events";
    public static final String RIDER_LOCATIONS = "rider.locations";

    public static final String DLT_SUFFIX = ".DLT";

    private Topics() {
    }

    public static String deadLetter(String topic) {
        return topic + DLT_SUFFIX;
    }
}
