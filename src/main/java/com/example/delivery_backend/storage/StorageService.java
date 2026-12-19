package com.example.delivery_backend.storage;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.AppProperties;
import com.example.delivery_backend.common.CryptoService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Presigned uploads for bill photos (PLANS/02 storage/, PLANS/10 /uploads/bill): 5 minute URLs, image/jpeg, ≤ 2 MB.
 * Providers: "none" (503), "local" (dev: files on disk behind an HMAC-signed URL) and "s3" (any S3-compatible
 * private bucket, e.g. Backblaze B2: the phone PUTs straight to the bucket, and size + JPEG are checked at /pickup).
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
    private final String bucket;
    private final S3Client s3;
    private final S3Presigner presigner;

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
        if (s3()) {
            AppProperties.S3 c = props.storage().s3();
            if (c == null || blank(c.region()) || blank(c.bucket()) || blank(c.accessKey()) || blank(c.secretKey())) {
                throw new IllegalStateException("STORAGE_PROVIDER=s3 needs STORAGE_S3_REGION, STORAGE_S3_BUCKET, "
                        + "STORAGE_S3_ACCESS_KEY and STORAGE_S3_SECRET_KEY (and STORAGE_S3_ENDPOINT for B2/R2/Garage)");
            }
            var credentials = StaticCredentialsProvider.create(AwsBasicCredentials.create(c.accessKey(), c.secretKey()));
            // Path-style URLs (endpoint/bucket/key) work on every S3-compatible store; B2 and Garage need them.
            S3Configuration pathStyle = S3Configuration.builder().pathStyleAccessEnabled(true).build();
            var client = S3Client.builder()
                    .region(Region.of(c.region()))
                    .credentialsProvider(credentials)
                    .serviceConfiguration(pathStyle)
                    // Newer SDKs add CRC checksums to every call; not every S3-compatible store accepts them.
                    .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
            var presign = S3Presigner.builder()
                    .region(Region.of(c.region()))
                    .credentialsProvider(credentials)
                    .serviceConfiguration(pathStyle);
            if (!blank(c.endpoint())) {
                client.endpointOverride(URI.create(c.endpoint()));
                presign.endpointOverride(URI.create(c.endpoint()));
            }
            this.bucket = c.bucket();
            this.s3 = client.build();
            this.presigner = presign.build();
            log.info("STORAGE_PROVIDER=s3: bill photos go to bucket {} at {}", bucket,
                    blank(c.endpoint()) ? "AWS " + c.region() : c.endpoint());
        } else {
            this.bucket = null;
            this.s3 = null;
            this.presigner = null;
        }
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private boolean s3() {
        return "s3".equalsIgnoreCase(props.storage().provider());
    }

    private boolean local() {
        return "local".equalsIgnoreCase(props.storage().provider());
    }

    public Map<String, Object> presignBillUpload(UUID userId) {
        if (!local() && !s3()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        String key = "bills/" + userId + "/" + UUID.randomUUID() + ".jpg";
        if (s3()) {
            // Content-Type is a signed header: the PUT must send exactly "Content-Type: image/jpeg".
            PresignedPutObjectRequest p = presigner.presignPutObject(r -> r
                    .signatureDuration(URL_TTL)
                    .putObjectRequest(o -> o.bucket(bucket).key(key).contentType("image/jpeg")));
            return Map.of("key", key, "putUrl", p.url().toString(), "expiresAt", p.expiration(),
                    "contentType", "image/jpeg", "maxBytes", MAX_BYTES);
        }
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

    /** True when files can be stored (local disk or an S3 bucket): chat photos are offered only then. */
    public boolean enabled() {
        return local() || s3();
    }

    /** Stores a file the server already checked (chat photos go through the API, unlike bill photos). */
    public void put(String key, byte[] bytes, String contentType) throws IOException {
        if (key.contains("..")) {
            throw ApiException.validation("Bad key");
        }
        if (s3()) {
            s3.putObject(r -> r.bucket(bucket).key(key).contentType(contentType), RequestBody.fromBytes(bytes));
            return;
        }
        if (!local()) {
            throw ApiException.unavailable("STORAGE_NOT_CONFIGURED", "Photo uploads are not configured on this server");
        }
        Path target = localPath(key);
        Files.createDirectories(target.getParent());
        Path tmp = Files.createTempFile(target.getParent(), "up", ".tmp");
        Files.write(tmp, bytes);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** The stored file, or empty if it is gone (deleted by a bucket lifecycle rule, for example). */
    public Optional<byte[]> get(String key) throws IOException {
        if (key.contains("..")) {
            return Optional.empty();
        }
        if (s3()) {
            try {
                return Optional.of(s3.getObjectAsBytes(r -> r.bucket(bucket).key(key)).asByteArray());
            } catch (NoSuchKeyException e) {
                return Optional.empty();
            }
        }
        if (!local()) {
            return Optional.empty();
        }
        Path file = localPath(key);
        return Files.exists(file) ? Optional.of(Files.readAllBytes(file)) : Optional.empty();
    }

    /** Deletes a stored file; a file that is already gone counts as deleted (retention jobs retry safely). */
    public void delete(String key) throws IOException {
        if (key == null || key.contains("..")) {
            return;
        }
        if (s3()) {
            try {
                s3.deleteObject(r -> r.bucket(bucket).key(key));
            } catch (NoSuchKeyException e) {
                // already gone
            } catch (S3Exception e) {
                if (e.statusCode() != 404) {
                    throw e;
                }
            }
            return;
        }
        if (local()) {
            Files.deleteIfExists(localPath(key));
        }
    }

    private Path localPath(String key) {
        Path target = dir.resolve(key).normalize();
        if (!target.startsWith(dir.normalize())) {
            throw ApiException.validation("Bad key");
        }
        return target;
    }

    public boolean exists(String key) {
        if (s3()) {
            return checkS3Upload(key);
        }
        if (!local()) {
            return true; // can't check without a provider; trust the key format
        }
        return Files.exists(dir.resolve(key).normalize());
    }

    /**
     * The bucket can't refuse a big or non-JPEG PUT, so the "local" checks happen here instead:
     * a bad file is deleted and the /pickup is refused with the same messages.
     */
    private boolean checkS3Upload(String key) {
        HeadObjectResponse head;
        try {
            head = s3.headObject(r -> r.bucket(bucket).key(key));
        } catch (NoSuchKeyException e) {
            return false;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
        if (head.contentLength() == null || head.contentLength() > MAX_BYTES) {
            s3.deleteObject(r -> r.bucket(bucket).key(key));
            throw ApiException.validation("Photo must be at most 2 MB");
        }
        byte[] start = head.contentLength() < 3 ? new byte[0]
                : s3.getObjectAsBytes(r -> r.bucket(bucket).key(key).range("bytes=0-2")).asByteArray();
        if (start.length < 3 || (start[0] & 0xFF) != 0xFF || (start[1] & 0xFF) != 0xD8) {
            s3.deleteObject(r -> r.bucket(bucket).key(key));
            throw ApiException.validation("Not a JPEG image");
        }
        return true;
    }
}
