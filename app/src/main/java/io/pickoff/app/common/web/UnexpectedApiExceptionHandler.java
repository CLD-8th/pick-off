package io.pickoff.app.common.web;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
class UnexpectedApiExceptionHandler {
    @ExceptionHandler(value = Exception.class,
            produces = {MediaType.APPLICATION_PROBLEM_JSON_VALUE, MediaType.APPLICATION_JSON_VALUE})
    ResponseEntity<ApiProblem> unexpected(Exception failure) throws Exception {
        // MVC와 보안 체인의 상태·헤더 처리는 원래 예외 해석에 맡긴다.
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ErrorResponse || cause instanceof AuthenticationException || cause instanceof AccessDeniedException) {
                throw failure;
            }
        }
        return ApiExceptionHandler.problem(500, "INTERNAL_ERROR");
    }
}
