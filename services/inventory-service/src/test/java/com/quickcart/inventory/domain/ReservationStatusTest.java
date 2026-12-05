package com.quickcart.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ReservationStatusTest {

    @ParameterizedTest
    @CsvSource({
            // status,   holdsStock, canConfirm, canRelease, canCommit
            "HELD,       true,       true,       true,       false",
            "CONFIRMED,  true,       false,      true,       true",
            "RELEASED,   false,      false,      false,      false",
            "COMMITTED,  false,      false,      false,      false",
            "EXPIRED,    false,      false,      false,      false"})
    void transitions(ReservationStatus status, boolean holdsStock, boolean canConfirm, boolean canRelease, boolean canCommit) {
        assertThat(status.holdsStock()).isEqualTo(holdsStock);
        assertThat(status.canConfirm()).isEqualTo(canConfirm);
        assertThat(status.canRelease()).isEqualTo(canRelease);
        assertThat(status.canCommit()).isEqualTo(canCommit);
    }
}
