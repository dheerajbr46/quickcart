package com.quickcart.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.UUID;

import org.junit.jupiter.api.Test;

class GeoPointTest {

    @Test
    void oneDegreeOfLatitude_isAbout111Km() {
        double metres = new GeoPoint(17.0, 78.0).distanceMetresTo(new GeoPoint(18.0, 78.0));

        assertThat(metres).isCloseTo(111_195.0, within(1.0));   // 2πR / 360 with R = 6,371,008.8 m
    }

    @Test
    void distanceToSelf_isZero() {
        GeoPoint point = new GeoPoint(17.4401, 78.3489);

        assertThat(point.distanceMetresTo(point)).isZero();
    }

    @Test
    void outOfRangeCoordinates_areRejected() {
        assertThatThrownBy(() -> new GeoPoint(91, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GeoPoint(0, -181)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void store_servesPointsUpToAndIncludingItsRadius() {
        GeoPoint centre = new GeoPoint(17.0, 78.0);
        GeoPoint point = new GeoPoint(17.01, 78.0);
        int distance = (int) Math.ceil(centre.distanceMetresTo(point));

        assertThat(new Store(UUID.randomUUID(), "s", centre, distance, true).serves(point)).isTrue();
        assertThat(new Store(UUID.randomUUID(), "s", centre, distance - 2, true).serves(point)).isFalse();
        assertThat(new Store(UUID.randomUUID(), "s", centre, distance, false).serves(point)).isFalse();
    }
}
