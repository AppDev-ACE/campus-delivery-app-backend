package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

@V1Api
@RestController
public class ChatController {

    public record MessageBody(@NotBlank @Size(max = 64) String clientMsgId, @NotBlank @Size(max = 500) String body) {
    }

    private final ChatService chat;

    public ChatController(ChatService chat) {
        this.chat = chat;
    }

    @GetMapping("/v1/chats/{requestId}/messages")
    public Map<String, Object> list(AuthPrincipal principal, @PathVariable UUID requestId,
                                    @RequestParam(required = false) UUID after, @RequestParam(required = false) UUID before,
                                    @RequestParam(defaultValue = "false") boolean latest,
                                    @RequestParam(defaultValue = "50") int limit) {
        return Map.of("items", chat.list(requestId, principal.userId(), after, before, latest, limit),
                "imageUploadEnabled", chat.imageUploadEnabled());
    }

    @PostMapping("/v1/chats/{requestId}/messages")
    public Map<String, Object> send(AuthPrincipal principal, @PathVariable UUID requestId, @Valid @RequestBody MessageBody body) {
        return chat.send(requestId, principal.requireUser(), body.clientMsgId(), body.body());
    }

    /** Multipart form with one "photo" part (JPEG or PNG, at most 4 MB). The path id is the clientMsgId. */
    @PutMapping(value = "/v1/chats/{requestId}/images/{imageId}", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String, Object> sendImage(AuthPrincipal principal, @PathVariable UUID requestId, @PathVariable String imageId,
                                         @RequestPart("photo") MultipartFile photo) throws IOException {
        return chat.sendImage(requestId, principal.requireUser(), imageId, photo.getBytes());
    }

    @GetMapping("/v1/chats/{requestId}/images/{imageId}")
    public ResponseEntity<byte[]> image(AuthPrincipal principal, @PathVariable UUID requestId, @PathVariable String imageId)
            throws IOException {
        ChatService.Image image = chat.image(requestId, principal.userId(), imageId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.contentType()))
                .cacheControl(CacheControl.noStore().cachePrivate())
                .body(image.bytes());
    }
}
