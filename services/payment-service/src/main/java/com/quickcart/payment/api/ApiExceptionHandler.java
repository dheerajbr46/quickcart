package com.quickcart.payment.api;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

import com.quickcart.payment.application.WebhookService;
import com.quickcart.payment.client.SettlementUnavailableException;

import tools.jackson.core.JacksonException;

@RestControllerAdvice
class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    @ExceptionHandler(PaymentController.PaymentNotFoundException.class)
    ProblemDetail paymentNotFound(PaymentController.PaymentNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", e.getMessage());
    }

    /** 404 makes the PSP retry the webhook later. */
    @ExceptionHandler(WebhookService.PaymentNotFoundException.class)
    ProblemDetail webhookPaymentNotFound(WebhookService.PaymentNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", e.getMessage());
    }

    @ExceptionHandler(ReconciliationController.RunNotFoundException.class)
    ProblemDetail runNotFound(ReconciliationController.RunNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "RECONCILIATION_NOT_FOUND", e.getMessage());
    }

    /** Nothing was compared or stored; the operator (or tomorrow's job) runs it again. */
    @ExceptionHandler(SettlementUnavailableException.class)
    ProblemDetail settlementUnavailable(SettlementUnavailableException e) {
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "PSP_UNAVAILABLE", e.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, JacksonException.class})
    ProblemDetail badRequest(Exception e) {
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
