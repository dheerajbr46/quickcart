package com.quickcart.order.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.messaging.MessagingJson;

/**
 * SHA-256 of the canonical request: normalized items (merged, SKU-sorted) and a fixed field order,
 * so "same request" means same meaning, not same bytes (item order and whitespace do not matter).
 */
final class RequestHash {

    private RequestHash() {
    }

    static String of(GeoPoint dropoff, List<LineItem> normalizedItems, String paymentMethodToken) {
        String canonical = MessagingJson.MAPPER.writeValueAsString(new Canonical(dropoff, normalizedItems, paymentMethodToken));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Canonical(GeoPoint dropoff, List<LineItem> items, String paymentMethodToken) {
    }
}
