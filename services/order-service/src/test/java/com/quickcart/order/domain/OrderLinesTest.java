package com.quickcart.order.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.quickcart.contracts.LineItem;

class OrderLinesTest {

    @Test
    void normalize_mergesAndSorts() {
        assertThat(OrderLines.normalize(List.of(new LineItem("B", 1), new LineItem("A", 2), new LineItem("B", 3))))
                .containsExactly(new LineItem("A", 2), new LineItem("B", 4));
    }

    @Test
    void normalize_rejectsMergedQuantityAboveTen_andMoreThanTwentySkus() {
        assertThatThrownBy(() -> OrderLines.normalize(List.of(new LineItem("A", 6), new LineItem("A", 5))))
                .isInstanceOf(InvalidOrderException.class);
        assertThatThrownBy(() -> OrderLines.normalize(IntStream.range(0, 21).mapToObj(i -> new LineItem("S" + i, 1)).toList()))
                .isInstanceOf(InvalidOrderException.class);
        assertThatThrownBy(() -> OrderLines.normalize(List.of())).isInstanceOf(InvalidOrderException.class);
    }
}
