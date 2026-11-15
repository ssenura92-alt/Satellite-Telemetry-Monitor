package com.satellite.api;

import jakarta.validation.ConstraintViolationException;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import jakarta.servlet.http.HttpServletRequest;

@RestControllerAdvice
public class ApiExceptionHandler {
    @ExceptionHandler(ApiException.class) ResponseEntity<?> handle(ApiException e) {
        return ResponseEntity.status(e.status()).body(Map.of("error", Map.of("code", e.code(), "message", e.getMessage(), "timestamp", Instant.now())));
    }
    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
            IllegalArgumentException.class, HttpMessageNotReadableException.class,
            MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<?> invalid(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("error", Map.of("code", "VALIDATION_ERROR", "message", e.getMessage(), "timestamp", Instant.now())));
    }
    @ExceptionHandler(Exception.class) ResponseEntity<?> unexpected(Exception e, HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        if ((accept != null && accept.contains("text/event-stream"))
                || "/api/v1/stream".equals(request.getRequestURI())) return ResponseEntity.ok().build();
        return ResponseEntity.internalServerError().body(Map.of("error", Map.of("code", "INTERNAL_ERROR", "message", "Unexpected server error", "timestamp", Instant.now())));
    }
}
