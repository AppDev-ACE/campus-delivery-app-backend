package com.example.delivery_backend.security;

import com.example.delivery_backend.common.Json;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * LOCAL DEVELOPMENT ONLY (app.auth.mode=dev). Accepts unsigned tokens of the form
 * {@code dev.<base64url JSON>} with fields uid, email, phone, name, admin, so the API can be exercised
 * without a Firebase project. Anyone can mint these, so this must never be enabled on a reachable server.
 */
public class DevTokenVerifier implements TokenVerifier {

    @Override
    public VerifiedToken verify(String token) {
        if (!token.startsWith("dev.")) {
            throw new InvalidTokenException("Dev mode expects tokens of the form dev.<base64url json>", false);
        }
        JsonNode node;
        try {
            node = Json.tree(new String(Base64.getUrlDecoder().decode(token.substring(4)), StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new InvalidTokenException("Malformed dev token", false);
        }
        String uid = text(node, "uid");
        String email = text(node, "email");
        if (uid == null || email == null) {
            throw new InvalidTokenException("Dev token needs uid and email", false);
        }
        return new VerifiedToken(uid, email, true, true, text(node, "phone"), text(node, "name"), null,
                node.path("admin").asBoolean(false));
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
