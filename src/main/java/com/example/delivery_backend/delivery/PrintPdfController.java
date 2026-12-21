package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

@V1Api
@RestController
public class PrintPdfController {
    private final PrintPdfService pdfs;
    private final RequestService requests;

    public PrintPdfController(PrintPdfService pdfs, RequestService requests) {
        this.pdfs = pdfs;
        this.requests = requests;
    }

    @PutMapping(value = "/v1/print-uploads/{id}", consumes = PrintPdfService.CONTENT_TYPE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void upload(AuthPrincipal principal, @PathVariable UUID id,
                       @RequestHeader(value = "X-File-Name", defaultValue = "Print.pdf") String name,
                       HttpServletRequest request) throws IOException {
        pdfs.upload(principal.requireUser().id(), id, name, request.getContentLengthLong(), request.getInputStream());
    }

    @GetMapping("/v1/requests/{id}/print-pdf")
    public ResponseEntity<InputStreamResource> download(AuthPrincipal principal, @PathVariable UUID id) throws IOException {
        UUID user = principal.requireUser().id();
        var pdf = pdfs.forDownload(requests.visible(id, user), user);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .contentType(MediaType.APPLICATION_PDF).contentLength(pdf.size())
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(pdf.fileName(), StandardCharsets.UTF_8).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .body(new InputStreamResource(pdfs.open(pdf)));
    }
}
