package com.example.delivery_backend.common;

import java.security.SecureRandom;
import java.util.UUID;

/** Time-ordered UUIDv7 ids (the plan's "ULID stored as uuid"): sortable by creation time, not guessable. */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();

    private Ids() {
    }

    public static UUID newId() {
        long millis = System.currentTimeMillis();
        long randA = RANDOM.nextInt(1 << 12);
        long msb = (millis << 16) | (0x7L << 12) | randA;
        long lsb = (RANDOM.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }

    /** Short display id for receipts and Live Activities, e.g. "#A7F3". */
    public static String shortId(UUID id) {
        String hex = id.toString().replace("-", "");
        return "#" + hex.substring(hex.length() - 4).toUpperCase();
    }
}
