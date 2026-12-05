package com.example.delivery_backend.security;

public interface TokenVerifier {

    /** @throws InvalidTokenException if the token is malformed, expired, or not signed for our project. */
    VerifiedToken verify(String bearerToken);

    class InvalidTokenException extends RuntimeException {
        private final boolean expired;

        public InvalidTokenException(String message, boolean expired) {
            super(message);
            this.expired = expired;
        }

        public boolean expired() {
            return expired;
        }
    }
}
