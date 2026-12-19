package com.example.delivery_backend.common;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.WebRequest;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.function.Supplier;

/** A weak validator survives JSON object field reordering and proxy compression. */
public final class ReadResponse {
    private ReadResponse() {
    }

    public static String tag(String prefix, Object revision) {
        String hash = CryptoService.sha256Hex(Json.write(revision).getBytes(StandardCharsets.UTF_8));
        return "W/\"" + prefix + "-" + hash + "\"";
    }

    /** Check before building a role-specific response, after checking access to the resource. */
    public static ResponseEntity<Map<String, Object>> conditional(WebRequest request, String etag,
                                                                 Supplier<Map<String, Object>> render) {
        boolean unchanged = request.checkNotModified(etag);
        return ResponseEntity.status(unchanged ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                .cacheControl(CacheControl.noCache().cachePrivate())
                .varyBy(HttpHeaders.AUTHORIZATION).eTag(etag).body(unchanged ? null : render.get());
    }
}
