package com.example.delivery_backend.storage;

import com.example.delivery_backend.common.V1Api;
import com.example.delivery_backend.security.AuthPrincipal;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

@V1Api
@RestController
public class UploadController {

    private final StorageService storage;

    public UploadController(StorageService storage) {
        this.storage = storage;
    }

    /** → {key, putUrl, expiresAt}: PUT the JPEG (≤ 2 MB) to putUrl, then send key with /pickup. */
    @PostMapping("/v1/uploads/bill")
    public Map<String, Object> presign(AuthPrincipal principal) {
        return storage.presignBillUpload(principal.userId());
    }

    /** Target of a "local" provider presigned URL (signed, short-lived; no bearer token). */
    @PutMapping("/v1/uploads/local/**")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void localUpload(HttpServletRequest request, @RequestParam long exp, @RequestParam String sig) throws IOException {
        String key = request.getRequestURI().substring("/v1/uploads/local/".length());
        storage.acceptLocalUpload(key, exp, sig, request.getContentType(), request.getInputStream());
    }
}
