package com.example.delivery_backend.security;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.me.UserRow;
import org.springframework.http.HttpStatus;

import java.util.UUID;

/**
 * The authenticated caller of a /v1 request. {@code user} is null only on /v1/me/** before bootstrap.
 * Inject it into a controller method by declaring a parameter of this type.
 */
public record AuthPrincipal(VerifiedToken token, UUID collegeId, UserRow user) {

    public static final String ATTRIBUTE = AuthPrincipal.class.getName();

    public UserRow requireUser() {
        if (user == null) {
            throw new ApiException(HttpStatus.FORBIDDEN, "BOOTSTRAP_REQUIRED", "Call POST /v1/me/bootstrap first");
        }
        return user;
    }

    public UUID userId() {
        return requireUser().id();
    }
}
