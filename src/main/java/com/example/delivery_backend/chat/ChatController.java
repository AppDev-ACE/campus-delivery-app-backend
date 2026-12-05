package com.example.delivery_backend.chat;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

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
                                    @RequestParam(required = false) UUID after, @RequestParam(defaultValue = "50") int limit) {
        return Map.of("items", chat.list(requestId, principal.userId(), after, limit));
    }

    @PostMapping("/v1/chats/{requestId}/messages")
    public Map<String, Object> send(AuthPrincipal principal, @PathVariable UUID requestId, @Valid @RequestBody MessageBody body) {
        return chat.send(requestId, principal.requireUser(), body.clientMsgId(), body.body());
    }
}
