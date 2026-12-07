package com.group.usbshield.server.common;
import com.group.usbshield.server.auth.AdminIdentity;
import com.group.usbshield.server.auth.AuditedAdminAction;
import com.group.usbshield.server.auth.WorkspaceAudit;
import java.sql.SQLTransientConnectionException;
import java.time.Instant;
import java.util.Map;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.*;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;
@RestControllerAdvice
@RequiredArgsConstructor
public class ApiExceptionHandler {
    private final WorkspaceAudit audit;

    public static Map<String,Object> body(int status, String message) {
        return Map.of("status",status,"message",message,"timestamp",Instant.now().toString());
    }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<?> status(ResponseStatusException e, HttpServletRequest request) {
        int status = e.getStatusCode().value();
        if (status == 400 || status == 409) auditRejection(request);
        return ResponseEntity.status(e.getStatusCode()).body(body(e.getStatusCode().value(), e.getReason()==null?"Request rejected":e.getReason()));
    }
    @ExceptionHandler({org.springframework.web.bind.MethodArgumentNotValidException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        jakarta.validation.ConstraintViolationException.class})
    ResponseEntity<?> invalid(HttpServletRequest request) {
        auditRejection(request);
        return ResponseEntity.badRequest().body(body(400, "Invalid request fields"));
    }
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    ResponseEntity<?> conflict(HttpServletRequest request) {
        auditRejection(request);
        return ResponseEntity.status(409).body(body(409, "Conflicting data"));
    }

    private void auditRejection(HttpServletRequest request) {
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)
                || !(request.getUserPrincipal() instanceof Authentication authentication)
                || !authentication.isAuthenticated()
                || !(authentication.getPrincipal() instanceof AdminIdentity admin)) return;
        var action = handler.getMethodAnnotation(AuditedAdminAction.class);
        if (action != null) audit.recordRejection(admin, action.value());
    }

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
