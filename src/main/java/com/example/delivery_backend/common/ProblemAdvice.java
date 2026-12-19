package com.example.delivery_backend.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;
import java.util.stream.Collectors;

/** problem+json for every /v1 controller (those annotated {@link V1Api}). */
@RestControllerAdvice(annotations = V1Api.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ProblemAdvice {

    private static final Logger log = LoggerFactory.getLogger(ProblemAdvice.class);
    private static final MediaType PROBLEM = MediaType.parseMediaType(Problems.MEDIA_TYPE);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> api(ApiException ex) {
        return problem(ex.status().value(), ex.code(), ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> invalid(MethodArgumentNotValidException ex) {
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> e.getField() + ": " + e.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return problem(400, "VALIDATION_FAILED", detail);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class, MissingRequestHeaderException.class})
    public ResponseEntity<Map<String, Object>> unreadable(Exception ex) {
        return problem(400, "VALIDATION_FAILED", "Malformed request: " + ex.getClass().getSimpleName());
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> tooLarge(Exception ex, jakarta.servlet.http.HttpServletRequest request) {
        return problem(413, attachment(request) ? "ATTACHMENT_SIZE" : "CHAT_IMAGE_SIZE", "Photo must be at most 4 MB");
    }

    private static boolean attachment(jakarta.servlet.http.HttpServletRequest request) {
        return request.getRequestURI().contains("/attachments/");
    }

    @ExceptionHandler({org.springframework.web.multipart.support.MissingServletRequestPartException.class,
            org.springframework.web.multipart.MultipartException.class})
    public ResponseEntity<Map<String, Object>> badPart(Exception ex, jakarta.servlet.http.HttpServletRequest request) {
        return problem(400, attachment(request) ? "ATTACHMENT_INVALID" : "CHAT_IMAGE_INVALID",
                "Attach a JPEG or PNG photo in the \"photo\" field");
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> method(HttpRequestMethodNotSupportedException ex) {
        return problem(405, "METHOD_NOT_ALLOWED", ex.getMessage());
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> unexpected(Exception ex) {
        log.error("Unhandled error", ex);
        return problem(500, "INTERNAL", "Something went wrong. Please try again.");
    }

    private ResponseEntity<Map<String, Object>> problem(int status, String code, String detail) {
        return ResponseEntity.status(status).contentType(PROBLEM)
                .body(Problems.body(status, code, Problems.title(status), detail));
    }
}
