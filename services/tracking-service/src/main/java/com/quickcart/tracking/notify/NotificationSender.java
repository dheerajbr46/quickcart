package com.quickcart.tracking.notify;

/** Customer notifications (SMS/push in a real system). */
public interface NotificationSender {

    void send(String customerId, String orderId, String message);
}
