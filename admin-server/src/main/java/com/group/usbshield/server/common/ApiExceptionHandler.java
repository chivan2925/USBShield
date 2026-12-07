package com.group.usbshield.server.common;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.*;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
@RestControllerAdvice
public class ApiExceptionHandler {
    public static Map<String,Object> body(int status, String message) {
        return Map.of("status",status,"message",message,"timestamp",Instant.now().toString());
    }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> status(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(body(e.getStatusCode().value(), e.getReason()==null?"Request rejected":e.getReason()));
    }
    @ExceptionHandler({org.springframework.web.bind.MethodArgumentNotValidException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        jakarta.validation.ConstraintViolationException.class})
    ResponseEntity<?> invalid(Exception e) {return ResponseEntity.badRequest().body(body(400,"Invalid request fields"));}
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    ResponseEntity<?> conflict(Exception e) {return ResponseEntity.status(409).body(body(409,"Conflicting data"));}

    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class})
    ResponseEntity<?> databaseUnavailable(RuntimeException failure, HttpServletRequest request) {
        if (!request.getRequestURI().substring(request.getContextPath().length()).startsWith("/api/agent/")
                || !isConnectionAcquisitionFailure(failure)) throw failure;
        return agentOverloaded();
    }

    public static boolean isConnectionAcquisitionFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof CannotGetJdbcConnectionException || cause instanceof SQLTransientConnectionException) {
                return true;
            }
        }
        return false;
    }

    public static ResponseEntity<Map<String, Object>> agentOverloaded() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "3")
                .body(body(503, "Central is temporarily unavailable"));
    }
}
