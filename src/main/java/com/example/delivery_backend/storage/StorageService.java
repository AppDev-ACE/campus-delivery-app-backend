package com.example.delivery_backend.storage;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

/**
 * Presigned uploads for bill photos (PLANS/02 storage/, PLANS/10 /uploads/bill): 5 minute URLs, image/jpeg, ≤ 2 MB.
 * Providers: "none" (503) and "local" (dev: files on disk behind an HMAC-signed URL). An S3 provider is still to do.
 */
@Service
public class StorageService {

    private static final Logger log = LoggerFactory.getLogger(StorageService.class);
    public static final long MAX_BYTES = 2 * 1024 * 1024;
    private static final Duration URL_TTL = Duration.ofMinutes(5);

    private final AppProperties props;
    private final Clock clock;
    private final String signingKey;
    private final Path dir;

    public StorageService(AppProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
        String key = props.storage().signingKey();
        if (key == null || key.isBlank()) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            key = Base64.getEncoder().encodeToString(random);
        }
        this.signingKey = key;
        this.dir = Path.of(props.storage().localDir() == null ? "./uploads" : props.storage().localDir());
        if (local()) {
            log.warn("STORAGE_PROVIDER=local: bill photos are stored on this server's disk in {} (fine for one server; back it up, or move to S3).", dir.toAbsolutePath());
        }
    }

    private boolean local() {
        return "local".equalsIgnoreCase(props.storage().provider());
    }

    public Map<String, Object> presignBillUpload(UUID userId) {
        if (!local()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        String key = "bills/" + userId + "/" + UUID.randomUUID() + ".jpg";
        Instant expires = clock.instant().plus(URL_TTL);
        String sig = CryptoService.hmacHex(signingKey, key + "|" + expires.getEpochSecond());
        String url = props.publicBaseUrl() + "/v1/uploads/local/" + key + "?exp=" + expires.getEpochSecond() + "&sig=" + sig;
        return Map.of("key", key, "putUrl", url, "expiresAt", expires, "contentType", "image/jpeg", "maxBytes", MAX_BYTES);
    }

    /** Key must belong to the uploading user (bills/{userId}/...). */
    public boolean ownedBy(String key, UUID userId) {
        return key != null && key.startsWith("bills/" + userId + "/") && !key.contains("..");
    }

    public void acceptLocalUpload(String key, long exp, String sig, String contentType, InputStream body) throws IOException {
        if (!local()) {
            throw ApiException.notFound();
        }
        String expected = CryptoService.hmacHex(signingKey, key + "|" + exp);
        if (!CryptoService.constantTimeEquals(expected, sig) || Instant.ofEpochSecond(exp).isBefore(clock.instant())) {
            throw ApiException.forbidden("UPLOAD_URL_INVALID", "Upload URL is invalid or expired");
        }
        if (!"image/jpeg".equalsIgnoreCase(contentType) || key.contains("..")) {
            throw ApiException.validation("Only image/jpeg is accepted");
        }
        byte[] bytes = body.readNBytes((int) MAX_BYTES + 1);
        if (bytes.length > MAX_BYTES) {
            throw ApiException.validation("Photo must be at most 2 MB");
        }
        if (bytes.length < 3 || (bytes[0] & 0xFF) != 0xFF || (bytes[1] & 0xFF) != 0xD8) {
            throw ApiException.validation("Not a JPEG image");
        }
        Path target = dir.resolve(key).normalize();
        if (!target.startsWith(dir.normalize())) {
            throw ApiException.validation("Bad key");
        }
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "up", ".tmp");
        Files.write(tmp, bytes);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    public boolean exists(String key) {
        if (!local()) {
            return true; // can't check without a provider; trust the key format
        }
        return Files.exists(dir.resolve(key).normalize());
    }
}
