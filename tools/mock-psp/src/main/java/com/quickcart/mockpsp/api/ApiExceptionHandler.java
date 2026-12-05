package com.quickcart.mockpsp.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.quickcart.mockpsp.domain.IllegalPspStateException;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(PspController.NotFoundException.class)
    ProblemDetail notFound(PspController.NotFoundException e) {
        // A specific code: a generic 404 (wrong URL) must never be read as "the PSP has no such authorization".
        return problem(HttpStatus.NOT_FOUND, "AUTHORIZATION_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(PspController.IdempotencyKeyReusedException.class)
    ProblemDetail keyReused(PspController.IdempotencyKeyReusedException e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED", e.getMessage());
    }

    @ExceptionHandler(IllegalPspStateException.class)
    ProblemDetail illegalState(IllegalPspStateException e) {
        return problem(HttpStatus.CONFLICT, "INVALID_STATE", e.getMessage());
    }

    @ExceptionHandler(PspController.InjectedFailureException.class)
    ProblemDetail injected(PspController.InjectedFailureException e) {
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INJECTED_FAILURE", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage());
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, status, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem
                && (problem.getProperties() == null || !problem.getProperties().containsKey("code"))) {
            problem.setProperty("code", status.value() == 400 ? "VALIDATION_FAILED" : HttpStatus.valueOf(status.value()).name());
        }
        return response;
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
