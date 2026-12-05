package com.quickcart.messaging;

import java.security.SecureRandom;
import java.util.UUID;

/** Generates UUIDv7 ids (RFC 9562): a 48-bit millisecond timestamp followed by random bits. */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static UUID newId() {
        return newId(System.currentTimeMillis());
    }

    static UUID newId(long epochMillis) {
        long mostSignificant = (epochMillis << 16)
                | 0x7000L                              // version 7
                | (RANDOM.nextLong() & 0x0FFFL);       // rand_a: 12 bits
        long leastSignificant = (RANDOM.nextLong() & 0x3FFF_FFFF_FFFF_FFFFL)
                | 0x8000_0000_0000_0000L;              // variant 10, then 62 random bits
        return new UUID(mostSignificant, leastSignificant);
    }
}
