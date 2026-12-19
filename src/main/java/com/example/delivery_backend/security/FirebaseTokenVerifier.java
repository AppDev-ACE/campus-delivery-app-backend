package com.example.delivery_backend.security;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.BadJOSEException;
import com.nimbusds.jose.proc.JWSVerificationKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.BadJWTException;
import com.nimbusds.jwt.proc.DefaultJWTClaimsVerifier;
import com.nimbusds.jwt.proc.DefaultJWTProcessor;

import java.net.URI;
import java.text.ParseException;
import java.util.Map;
import java.util.Set;

/**
 * Verifies Firebase Auth ID tokens locally (PLANS/03 §4.2): RS256 signature against Google's published keys
 * (cached by nimbus), issuer https://securetoken.google.com/{projectId}, audience = projectId, not expired.
 * No service account is needed for this.
 */
public class FirebaseTokenVerifier implements TokenVerifier {

    private static final String JWKS =
            "https://www.googleapis.com/service_accounts/v1/jwk/securetoken@system.gserviceaccount.com";

    private final DefaultJWTProcessor<SecurityContext> processor;

    public FirebaseTokenVerifier(String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw new IllegalStateException("FIREBASE_PROJECT_ID must be set when app.auth.mode=firebase "
                    + "(or set AUTH_MODE=dev for local development)");
        }
        try {
            JWKSource<SecurityContext> keys = JWKSourceBuilder.create(URI.create(JWKS).toURL()).retrying(true).build();
            processor = new DefaultJWTProcessor<>();
            processor.setJWSKeySelector(new JWSVerificationKeySelector<>(JWSAlgorithm.RS256, keys));
            processor.setJWTClaimsSetVerifier(new DefaultJWTClaimsVerifier<>(
                    projectId,
                    new JWTClaimsSet.Builder().issuer("https://securetoken.google.com/" + projectId).build(),
                    Set.of("sub", "exp", "iat", "auth_time")));
        } catch (Exception e) {
            throw new IllegalStateException("Could not set up Firebase token verification", e);
        }
    }

    @Override
    public VerifiedToken verify(String token) {
        JWTClaimsSet claims;
        try {
            claims = processor.process(token, null);
        } catch (BadJWTException e) {
            boolean expired = String.valueOf(e.getMessage()).toLowerCase().contains("expired");
            throw new InvalidTokenException(e.getMessage(), expired);
        } catch (ParseException | BadJOSEException e) {
            throw new InvalidTokenException("Invalid token", false);
        } catch (Exception e) {
            throw new InvalidTokenException("Token verification failed: " + e.getClass().getSimpleName(), false);
        }
        try {
            String uid = claims.getSubject();
            if (uid == null || uid.isBlank() || uid.length() > 128) {
                throw new InvalidTokenException("Invalid subject", false);
            }
            Map<String, Object> firebase = claims.getJSONObjectClaim("firebase");
            boolean google = false;
            if (firebase != null) {
                google = "google.com".equals(firebase.get("sign_in_provider"));
                if (!google && firebase.get("identities") instanceof Map<?, ?> identities) {
                    google = identities.containsKey("google.com");
                }
            }
            Boolean emailVerified = claims.getBooleanClaim("email_verified");
            return new VerifiedToken(
                    uid,
                    claims.getStringClaim("email"),
                    Boolean.TRUE.equals(emailVerified),
                    google,
                    claims.getStringClaim("phone_number"),
                    claims.getStringClaim("name"),
                    claims.getStringClaim("picture"),
                    "admin".equals(claims.getClaim("role")) || Boolean.TRUE.equals(claims.getClaim("admin")),
                    claims.getExpirationTime().toInstant());
        } catch (ParseException e) {
            throw new InvalidTokenException("Malformed claims", false);
        }
    }
}
