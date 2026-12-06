package com.quickcart.order.api;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.quickcart.order.application.OrderExceptions;
import com.quickcart.order.client.InventoryClientException;
import com.quickcart.order.client.InventoryUnavailableException;
import com.quickcart.order.domain.InvalidOrderException;

/** RFC 9457 problem details, each with a stable machine-readable {@code code}. */
@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(OrderExceptions.NoStoreInRange.class)
    ProblemDetail noStoreInRange(OrderExceptions.NoStoreInRange e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "NO_STORE_IN_RANGE", e.getMessage());
    }

    @ExceptionHandler(OrderExceptions.ProductsNotAvailable.class)
    ProblemDetail productsNotAvailable(OrderExceptions.ProductsNotAvailable e) {
        return withSkus(problem(HttpStatus.UNPROCESSABLE_CONTENT, "PRODUCT_NOT_AVAILABLE", e.getMessage()), e.skus());
    }

    @ExceptionHandler(OrderExceptions.OutOfStock.class)
    ProblemDetail outOfStock(OrderExceptions.OutOfStock e) {
        return withSkus(problem(HttpStatus.CONFLICT, "OUT_OF_STOCK", e.getMessage()), e.skus());
    }

    @ExceptionHandler(OrderExceptions.IdempotencyKeyReused.class)
    ProblemDetail idempotencyKeyReused(OrderExceptions.IdempotencyKeyReused e) {
        return problem(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED", e.getMessage());
    }

    @ExceptionHandler(OrderExceptions.OrderNotFound.class)
    ProblemDetail orderNotFound(OrderExceptions.OrderNotFound e) {
        return problem(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(OrderExceptions.NotYourOrders.class)
    ProblemDetail notYourOrders(OrderExceptions.NotYourOrders e) {
        return problem(HttpStatus.FORBIDDEN, "NOT_YOUR_ORDERS", e.getMessage());
    }

    @ExceptionHandler(InvalidOrderException.class)
    ProblemDetail invalidOrder(InvalidOrderException e) {
        return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", e.getMessage());
    }

    @ExceptionHandler(InventoryUnavailableException.class)
    ResponseEntity<ProblemDetail> inventoryUnavailable(InventoryUnavailableException e) {
        // The client gets a generic 503; the cause (timeout, reset, open breaker) must be in our logs (bug-log B32).
        log.warn("Placing an order failed, inventory unavailable: {}", e.getMessage(), e.getCause());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "2")
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, "INVENTORY_UNAVAILABLE", "Store service is unavailable, retry shortly"));
    }

    @ExceptionHandler(InventoryClientException.class)
    ProblemDetail inventoryRejected(InventoryClientException e) {
        return problem(HttpStatus.BAD_GATEWAY, "INVENTORY_ERROR", e.getMessage());
    }

    /** Framework-generated problems (validation, missing headers, bad JSON) get a code too. */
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

    private static ProblemDetail withSkus(ProblemDetail problem, List<String> skus) {
        problem.setProperty("skus", skus);
        return problem;
    }

    private static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        return problem;
    }
}
