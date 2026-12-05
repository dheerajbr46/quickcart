package com.quickcart.tracking.notify;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.stereotype.Component;

/** Logs instead of sending; a real provider would get the (orderId, status) pair as its idempotency key. */
@Component
@ConditionalOnMissingBean(value = NotificationSender.class, ignored = LogNotificationSender.class)
class LogNotificationSender implements NotificationSender {

    private static final Logger log = LoggerFactory.getLogger(LogNotificationSender.class);

    @Override
    public void send(String customerId, String orderId, String message) {
        log.info("SMS to customer {} (order {}): {}", customerId, orderId, message);
    }
}
