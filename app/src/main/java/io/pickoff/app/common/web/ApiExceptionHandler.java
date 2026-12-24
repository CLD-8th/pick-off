package io.pickoff.app.common.web;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.dto.HoldCommandRequest;
import io.pickoff.app.operations.dto.IdentityDecisionRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientConnectionException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE - 1)
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(value = {ServletRequestBindingException.class, MethodArgumentTypeMismatchException.class,
            HandlerMethodValidationException.class, MethodArgumentNotValidException.class,
            HttpMessageNotReadableException.class},
            produces = {MediaType.APPLICATION_PROBLEM_JSON_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<ApiProblem> invalidInput(Exception error, HttpServletRequest request) {
        Class<?> inputType = null;
        if (error instanceof MethodArgumentNotValidException invalid) inputType = invalid.getParameter().getParameterType();
        if (error instanceof HandlerMethodValidationException invalid && invalid.getParameterValidationResults().size() == 1) {
            inputType = invalid.getParameterValidationResults().getFirst().getMethodParameter().getParameterType();
        }
        if (inputType == BigMatchReservationRequest.class) return problem(422, "INVALID_BIG_MATCH_WINDOW");
        if (inputType == HoldCommandRequest.class || inputType == IdentityDecisionRequest.class) return problem(422, "INVALID_DECISION");
        if (inputType != null && inputType.getEnclosingClass() == ManualFixtureRequests.class) return problem(422, "INVALID_MANUAL_FIXTURE");
        return problem(400, "INVALID_REQUEST");
    }

    @ExceptionHandler(value = ResponseStatusException.class,
            produces = {MediaType.APPLICATION_PROBLEM_JSON_VALUE, MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<ApiProblem> requestFailure(ResponseStatusException error, HttpServletRequest request) {
        String reason = error.getReason();
        return problem(error.getStatusCode().value(), reason != null && reason.matches("[A-Z][A-Z0-9_]*") ? reason : "REQUEST_FAILED");
    }

    static ResponseEntity<ApiProblem> problem(int status, String code) {
        String requestId = UUID.randomUUID().toString();
        log.info("requestId={} code={} status={}", requestId, code, status);
        var response = ResponseEntity.status(status).cacheControl(CacheControl.noStore()).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .header("X-Request-Id", requestId);
        if (status == 503) response.header(HttpHeaders.RETRY_AFTER, "1");
        var knownStatus = HttpStatus.resolve(status);
        String title = knownStatus == null ? "Request failed" : knownStatus.getReasonPhrase();
        return response.body(new ApiProblem(URI.create("about:blank"), title, status, code, requestId));
    }

    @ExceptionHandler(value = {DatabaseBusyException.class, DataAccessResourceFailureException.class,
            CannotCreateTransactionException.class, SQLTransientConnectionException.class,
            SQLNonTransientConnectionException.class, SQLRecoverableException.class})
    public ResponseEntity<ApiProblem> databaseUnavailable(Exception error) {
        boolean busy = false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof DatabaseBusyException) {
                busy = true;
                break;
            }
        }
        String code = busy ? "SERVICE_BUSY" : "DB_UNAVAILABLE";
        String title = busy ? "잠시 후 다시 시도해 주세요" : "데이터베이스에 연결할 수 없습니다";
        String requestId = UUID.randomUUID().toString();
        log.warn("requestId={} code={}", requestId, code);
        return ResponseEntity.status(503).contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .cacheControl(CacheControl.noStore()).header(HttpHeaders.RETRY_AFTER, "1")
                .header("X-Request-Id", requestId)
                .body(new ApiProblem(URI.create("about:blank"), title, 503, code, requestId));
    }
}
