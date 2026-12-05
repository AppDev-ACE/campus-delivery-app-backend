package com.example.delivery_backend.security;

/** Claims we use from a verified Firebase ID token. */
public record VerifiedToken(
        String uid,
        String email,
        boolean emailVerified,
        boolean googleIdentity,
        String phoneNumber,
        String name,
        String picture,
        boolean admin
) {
}
