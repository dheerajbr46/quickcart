package com.quickcart.dispatch.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

import com.quickcart.contracts.GeoPoint;

class EtaTest {

    static final GeoPoint GACHIBOWLI = new GeoPoint(17.4401, 78.3489);
    static final GeoPoint MADHAPUR = new GeoPoint(17.4483, 78.3915);

    @Test
    void haversine_matchesAKnownDistance() {
        // One degree of latitude is ~111.2 km on the mean-radius sphere.
        assertThat(new GeoPoint(0, 0).distanceMetresTo(new GeoPoint(1, 0))).isCloseTo(111_195, within(5.0));
        assertThat(GACHIBOWLI.distanceMetresTo(MADHAPUR)).isCloseTo(4_600, within(100.0));
        assertThat(GACHIBOWLI.distanceMetresTo(GACHIBOWLI)).isZero();
    }

    @Test
    void eta_isDistanceOverSpeed_riderToStoreToCustomer() {
        // 1 km at 20 km/h = 180 s
        GeoPoint a = new GeoPoint(0, 0);
        GeoPoint oneKmNorth = new GeoPoint(1000 / 111_195.0, 0);
        assertThat(Eta.seconds(null, a, oneKmNorth, 20)).isBetween(179, 181);
        assertThat(Eta.seconds(oneKmNorth, a, oneKmNorth, 20)).isBetween(359, 361);
    }
}
