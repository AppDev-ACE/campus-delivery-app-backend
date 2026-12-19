package com.example.delivery_backend.security;

import java.time.Instant;

/** Claims we use from a verified Firebase ID token. */
public record VerifiedToken(
        String uid,
        String email,
        boolean emailVerified,
        boolean googleIdentity,
        String phoneNumber,
        String name,
        String picture,
        boolean admin,
        Instant expiresAt
) {
    // Local development tokens have no expiry.
    public VerifiedToken(String uid, String email, boolean emailVerified, boolean googleIdentity,
                         String phoneNumber, String name, String picture, boolean admin) {
        this(uid, email, emailVerified, googleIdentity, phoneNumber, name, picture, admin, null);
    }

    public VerifiedToken asAdmin() {
        return new VerifiedToken(uid, email, emailVerified, googleIdentity, phoneNumber, name, picture, true, expiresAt);
    }
}
