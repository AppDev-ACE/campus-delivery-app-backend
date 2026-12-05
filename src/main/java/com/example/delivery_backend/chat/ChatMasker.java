package com.example.delivery_backend.chat;

import java.util.regex.Pattern;

/**
 * Hides contact details in chat (PLANS/08 §3, L26): Indian phone numbers (also spaced or dashed digit groups),
 * UPI ids / emails, and links become "•••".
 */
public final class ChatMasker {

    private static final String MASK = "•••";
    private static final Pattern PHONE = Pattern.compile("(?:\\+?91[\\s-]?)?(?<!\\d)[6-9](?:[\\s.-]?\\d){9}(?!\\d)");
    private static final Pattern UPI_OR_EMAIL = Pattern.compile("[\\w.+-]{2,}@[a-zA-Z][\\w.-]*");
    private static final Pattern LINK = Pattern.compile("(?i)\\b(?:https?://|www\\.)\\S+|\\b[\\w-]+\\.(?:com|in|me|io|ly|link|app)(?:/\\S*)?\\b");

    private ChatMasker() {
    }

    public record Result(String body, boolean masked) {
    }

    public static Result mask(String body) {
        String out = PHONE.matcher(body).replaceAll(MASK);
        out = UPI_OR_EMAIL.matcher(out).replaceAll(MASK);
        out = LINK.matcher(out).replaceAll(MASK);
        return new Result(out, !out.equals(body));
    }
}
