package com.quickcart.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

import com.quickcart.contracts.LineItem;

class ReservationLinesTest {

    @Test
    void normalize_sortsBySku_soEveryTransactionLocksRowsInTheSameOrder() {
        List<LineItem> lines = ReservationLines.normalize(List.of(
                new LineItem("VEG-002", 1), new LineItem("BAKERY-001", 2), new LineItem("DAIRY-001", 3)));

        assertThat(lines).extracting(LineItem::sku).containsExactly("BAKERY-001", "DAIRY-001", "VEG-002");
    }

    @Test
    void normalize_mergesRepeatedSkus() {
        assertThat(ReservationLines.normalize(List.of(new LineItem("A", 2), new LineItem("A", 3))))
                .containsExactly(new LineItem("A", 5));
    }

    @Test
    void normalize_rejectsEmptyOrInvalidLines() {
        assertThatThrownBy(() -> ReservationLines.normalize(List.of())).isInstanceOf(InvalidReservationException.class);
        assertThatThrownBy(() -> ReservationLines.normalize(List.of(new LineItem("A", 0)))).isInstanceOf(InvalidReservationException.class);
        assertThatThrownBy(() -> ReservationLines.normalize(List.of(new LineItem(" ", 1)))).isInstanceOf(InvalidReservationException.class);
    }

    @Test
    void normalize_enforcesOrderLimits() {
        assertThatThrownBy(() -> ReservationLines.normalize(List.of(new LineItem("A", 6), new LineItem("A", 5))))
                .isInstanceOf(InvalidReservationException.class);
        List<LineItem> tooMany = IntStream.range(0, 21).mapToObj(i -> new LineItem("S" + i, 1)).toList();
        assertThatThrownBy(() -> ReservationLines.normalize(tooMany)).isInstanceOf(InvalidReservationException.class);
    }
}
