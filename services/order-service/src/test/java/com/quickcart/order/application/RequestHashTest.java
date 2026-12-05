package com.quickcart.order.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.order.domain.OrderLines;

class RequestHashTest {

    static final GeoPoint DROPOFF = new GeoPoint(17.45, 78.37);

    @Test
    void sameMeaning_sameHash_regardlessOfItemOrderOrSplitLines() {
        String a = hash(List.of(new LineItem("B", 1), new LineItem("A", 2)), "tok");
        String b = hash(List.of(new LineItem("A", 1), new LineItem("B", 1), new LineItem("A", 1)), "tok");

        assertThat(a).isEqualTo(b).hasSize(64).matches("[0-9a-f]+");
    }

    @Test
    void anyDifferenceInMeaning_changesTheHash() {
        String base = hash(List.of(new LineItem("A", 1)), "tok");

        assertThat(hash(List.of(new LineItem("A", 2)), "tok")).isNotEqualTo(base);
        assertThat(hash(List.of(new LineItem("B", 1)), "tok")).isNotEqualTo(base);
        assertThat(hash(List.of(new LineItem("A", 1)), "tok2")).isNotEqualTo(base);
        assertThat(RequestHash.of(new GeoPoint(17.46, 78.37), OrderLines.normalize(List.of(new LineItem("A", 1))), "tok"))
                .isNotEqualTo(base);
    }

    private static String hash(List<LineItem> items, String token) {
        return RequestHash.of(DROPOFF, OrderLines.normalize(items), token);
    }
}
