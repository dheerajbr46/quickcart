package com.quickcart.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;

class PaymentStatusTest {

    @Test
    void transitions_matchTheSpec_exactly() {
        Map<PaymentStatus, Set<PaymentStatus>> allowed = Map.of(
                PaymentStatus.AUTH_PENDING, EnumSet.of(PaymentStatus.AUTH_UNKNOWN, PaymentStatus.AUTHORIZED, PaymentStatus.AUTH_FAILED, PaymentStatus.VOID_PENDING),
                PaymentStatus.AUTH_UNKNOWN, EnumSet.of(PaymentStatus.AUTHORIZED, PaymentStatus.AUTH_FAILED, PaymentStatus.VOID_PENDING),
                PaymentStatus.AUTHORIZED, EnumSet.of(PaymentStatus.CAPTURE_PENDING, PaymentStatus.VOID_PENDING),
                PaymentStatus.CAPTURE_PENDING, EnumSet.of(PaymentStatus.CAPTURED),
                PaymentStatus.VOID_PENDING, EnumSet.of(PaymentStatus.VOIDED),
                PaymentStatus.AUTH_FAILED, EnumSet.noneOf(PaymentStatus.class),
                PaymentStatus.CAPTURED, EnumSet.noneOf(PaymentStatus.class),
                PaymentStatus.VOIDED, EnumSet.noneOf(PaymentStatus.class));
        for (PaymentStatus from : PaymentStatus.values()) {
            for (PaymentStatus to : PaymentStatus.values()) {
                assertThat(from.canMoveTo(to)).as("%s -> %s", from, to).isEqualTo(allowed.get(from).contains(to));
            }
            assertThat(from.isTerminal()).isEqualTo(allowed.get(from).isEmpty());
        }
    }

    @Test
    void paymentIdFromKey_acceptsOnlyOurKeys() {
        UUID id = UUID.randomUUID();
        assertThat(Payment.paymentIdFromKey(id + ":AUTHORIZE")).isEqualTo(id);
        assertThat(Payment.paymentIdFromKey("something-else")).isNull();
        assertThat(Payment.paymentIdFromKey(null)).isNull();
        assertThat(Payment.paymentIdFromKey("zzzzzzzz-zzzz-zzzz-zzzz-zzzzzzzzzzzz:AUTHORIZE")).isNull();
    }
}
