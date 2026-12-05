package com.quickcart.inventory.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.quickcart.inventory.domain.InsufficientStockException;
import com.quickcart.inventory.domain.NoStoreInRangeException;
import com.quickcart.inventory.domain.ProductNotStockedException;
import com.quickcart.inventory.domain.StoreNotFoundException;

/** RFC 9457 problem details, each with a stable machine-readable {@code code}. */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(StoreNotFoundException.class)
    ProblemDetail storeNotFound(StoreNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "STORE_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(NoStoreInRangeException.class)
    ProblemDetail noStoreInRange(NoStoreInRangeException e) {
        return problem(HttpStatus.NOT_FOUND, "NO_STORE_IN_RANGE", e.getMessage());
    }

    @ExceptionHandler(ProductNotStockedException.class)
    ProblemDetail productNotStocked(ProductNotStockedException e) {
        return problem(HttpStatus.NOT_FOUND, "PRODUCT_NOT_STOCKED", e.getMessage());
    }

    @ExceptionHandler(InsufficientStockException.class)
    ProblemDetail insufficientStock(InsufficientStockException e) {
        return problem(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail badRequest(IllegalArgumentException e) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage());
    }

    /** Framework-generated problems (validation, bad parameters, 404 routes) get a code too. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode status, WebRequest request) {
        ResponseEntity<Object> response = super.handleExceptionInternal(ex, body, headers, status, request);
        if (response != null && response.getBody() instanceof ProblemDetail problem
                && (problem.getProperties() == null || !problem.getProperties().containsKey("code"))) {
            problem.setProperty("code", status.value() == 400 ? "VALIDATION_FAILED"
                    : HttpStatus.valueOf(status.value()).name());
        }
        return response;
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
