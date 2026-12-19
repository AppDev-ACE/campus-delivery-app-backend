package com.example.delivery_backend.storage;

import com.example.delivery_backend.common.ApiException;
import com.example.delivery_backend.common.ImageFiles;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** The server derives every key. A caller cannot submit another user's object key. */
public final class PhotoTransfer {
    private PhotoTransfer() {
    }

    public record Start(@NotBlank String contentType) {
    }

    public record Finish(@NotNull UUID uploadId, @NotBlank String contentType) {
    }

    public enum Kind {
        CHAT("chats", "CHAT_IMAGE"), ATTACHMENT("requests", "ATTACHMENT");

        private final String folder;
        private final String code;

        Kind(String folder, String code) {
            this.folder = folder;
            this.code = code;
        }

        void requireType(String type) {
            if (!"image/jpeg".equals(type) && !"image/png".equals(type)) {
                throw invalid();
            }
        }

        void requireSize(long size) {
            if (size > ImageFiles.MAX_BYTES) {
                throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, code + "_SIZE", "Photo must be at most 4 MB");
            }
            if (size <= 0) throw invalid();
        }

        ApiException invalid() {
            return new ApiException(HttpStatus.BAD_REQUEST, code + "_INVALID", "Attach a valid JPEG or PNG photo");
        }
    }

    public record Target(Kind kind, UUID request, UUID user, String clientId) {
        public Target {
            if (clientId == null || !clientId.matches("[A-Za-z0-9_-]{1,64}")) {
                throw kind.invalid();
            }
        }

        String pending(UUID upload, String type) {
            return "pending/" + kind.folder + "/" + request + "/" + user + "/" + clientId + "/"
                    + upload + ImageFiles.extension(type);
        }

        String immutable(String type) {
            return kind.folder + "/" + request + "/" + UUID.randomUUID() + ImageFiles.extension(type);
        }
    }

    public record Stored(String key, String contentType, int size) {
    }

    /** Never serialize this record directly. The local file path stays on the server. */
    public record Download(String contentType, URI getUrl, Instant expiresAt, Instant cacheUntil, Path file) {
        public byte[] bytes() throws IOException {
            if (file == null) throw new IllegalStateException("Use the direct download URL");
            return Files.readAllBytes(file);
        }

        public ResponseEntity<Map<String, Object>> grant() {
            Map<String, Object> data = new LinkedHashMap<>();
            if (getUrl == null) data.put("local", true);
            else data.put("getUrl", getUrl);
            data.put("expiresAt", expiresAt);
            data.put("contentType", contentType);
            if (cacheUntil != null) data.put("cacheUntil", cacheUntil);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate()).body(data);
        }

        /** Existing native image clients follow the redirect. S3 bytes never enter the JVM. */
        public ResponseEntity<byte[]> legacy() throws IOException {
            CacheControl control = CacheControl.noStore().cachePrivate();
            if (getUrl != null) {
                return ResponseEntity.status(HttpStatus.FOUND).location(getUrl).cacheControl(control).build();
            }
            return ResponseEntity.ok().contentType(MediaType.parseMediaType(contentType))
                    .cacheControl(control).body(bytes());
        }
    }
}
