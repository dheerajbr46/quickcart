package com.quickcart.mockpsp.webhook;

public record WebhookEvent(String pspEventId, String type, String pspReference, String idempotencyKey, long amountMinor,
        String currency) {

    public static final String AUTHORIZATION_SUCCEEDED = "AUTHORIZATION_SUCCEEDED";
    public static final String AUTHORIZATION_DECLINED = "AUTHORIZATION_DECLINED";
    public static final String CAPTURE_SUCCEEDED = "CAPTURE_SUCCEEDED";
    public static final String VOID_SUCCEEDED = "VOID_SUCCEEDED";
}
