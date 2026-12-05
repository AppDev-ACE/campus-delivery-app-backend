package com.example.delivery_backend.dto;

/** Only SASTRA university addresses (anything@sastra.ac.in, case-insensitive) may sign up or log in. */
public final class SastraEmail {

    public static final String DOMAIN = "@sastra.ac.in";

    // Local part without '@' or whitespace, then exactly the sastra.ac.in domain.
    public static final String REGEX = "(?i)^[^@\\s]+@sastra\\.ac\\.in$";

    public static final String MESSAGE = "Only @sastra.ac.in email addresses are allowed";

    private SastraEmail() {
    }

    public static String normalize(String email) {
        return email.trim().toLowerCase();
    }
}
