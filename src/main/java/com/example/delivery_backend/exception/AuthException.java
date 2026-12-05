package com.example.delivery_backend.exception;

import org.springframework.http.HttpStatus;

/** Auth failure carrying the HTTP status to return (401 bad credentials, 409 email taken). */
public class AuthException extends RuntimeException {

    private final HttpStatus status;

    public AuthException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}
