package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import com.example.delivery_backend.storage.PhotoTransfer;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

@V1Api
@RestController
public class RequestAttachmentController {

    private final RequestAttachmentService attachments;
    private final RequestService requests;

    public RequestAttachmentController(RequestAttachmentService attachments, RequestService requests) {
        this.attachments = attachments;
        this.requests = requests;
    }

    /** Multipart form with one "photo" part (JPEG or PNG, at most 4 MB). PUT: the path id makes retries safe. */
    @PutMapping(value = "/v1/requests/{id}/attachments/{clientId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> add(AuthPrincipal principal, @PathVariable UUID id, @PathVariable String clientId,
                                   @RequestPart("photo") MultipartFile photo) throws IOException {
        return attachments.add(id, principal.requireUser(), clientId, photo.getBytes());
    }

    @PutMapping("/v1/requests/{id}/attachments/{clientId}/upload")
    public ResponseEntity<Map<String, Object>> upload(AuthPrincipal principal, @PathVariable UUID id,
                                                       @PathVariable String clientId, @Valid @RequestBody PhotoTransfer.Start body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(attachments.start(id, principal.requireUser(), clientId, body.contentType()));
    }

    @PutMapping("/v1/requests/{id}/attachments/{clientId}/complete")
    public Map<String, Object> complete(AuthPrincipal principal, @PathVariable UUID id,
                                        @PathVariable String clientId, @Valid @RequestBody PhotoTransfer.Finish body)
            throws IOException {
        return attachments.finish(id, principal.requireUser(), clientId, body);
    }

    @GetMapping("/v1/requests/{id}/attachments/{attachmentId}/url")
    public ResponseEntity<Map<String, Object>> url(AuthPrincipal principal, @PathVariable UUID id,
                                                    @PathVariable UUID attachmentId) {
        return attachments.image(requests.visible(id, principal.userId()), attachmentId).grant();
    }

    @GetMapping("/v1/requests/{id}/attachments/{attachmentId}")
    public ResponseEntity<byte[]> image(AuthPrincipal principal, @PathVariable UUID id, @PathVariable UUID attachmentId)
            throws IOException {
        RequestRow r = requests.visible(id, principal.userId());
        return attachments.image(r, attachmentId).legacy();
    }

    @GetMapping("/v1/requests/{id}/bill-photo/{photoId}/url")
    public ResponseEntity<Map<String, Object>> billUrl(AuthPrincipal principal, @PathVariable UUID id,
                                                        @PathVariable String photoId) {
        return attachments.billImage(requests.visible(id, principal.userId()), photoId).grant();
    }

    @GetMapping("/v1/requests/{id}/bill-photo/{photoId}")
    public ResponseEntity<byte[]> billImage(AuthPrincipal principal, @PathVariable UUID id, @PathVariable String photoId)
            throws IOException {
        return attachments.billImage(requests.visible(id, principal.userId()), photoId).legacy();
    }
}
