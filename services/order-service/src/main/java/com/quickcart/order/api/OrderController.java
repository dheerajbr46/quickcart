package com.quickcart.order.api;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.contracts.GeoPoint;
import com.quickcart.contracts.LineItem;
import com.quickcart.order.application.OrderQueryService;
import com.quickcart.order.application.PlaceOrderService;
import com.quickcart.order.application.PlaceOrderService.PlaceOrderResult;
import com.quickcart.order.persistence.OrderRepository.OrderView;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

@RestController
@RequestMapping("/orders")
class OrderController {

    static final String CUSTOMER_HEADER = "X-Customer-Id";   // TODO(phase 3): take customerId from the JWT "sub" claim
    static final String IDEMPOTENCY_HEADER = "Idempotency-Key";

    private final PlaceOrderService placeOrder;
    private final OrderQueryService queries;

    OrderController(PlaceOrderService placeOrder, OrderQueryService queries) {
        this.placeOrder = placeOrder;
        this.queries = queries;
    }

    /** 202: the order is accepted and the saga runs asynchronously; poll GET or follow tracking. */
    @PostMapping
    ResponseEntity<OrderAccepted> place(
            @RequestHeader(CUSTOMER_HEADER) @NotBlank @Size(max = 64) String customerId,
            @RequestHeader(IDEMPOTENCY_HEADER) @NotBlank @Size(max = 128) String idempotencyKey,
            @Valid @RequestBody PlaceOrderRequest body) {
        PlaceOrderResult result = placeOrder.place(customerId, idempotencyKey,
                new GeoPoint(body.dropoff().lat(), body.dropoff().lng()),
                body.items().stream().map(item -> new LineItem(item.sku(), item.quantity())).toList(),
                body.paymentMethodToken());
        return ResponseEntity.accepted()
                .location(URI.create("/orders/" + result.orderId()))
                .header("Idempotent-Replayed", Boolean.toString(result.replayed()))
                .body(new OrderAccepted(result.orderId(), result.status().name()));
    }

    @GetMapping("/{orderId}")
    OrderView get(@PathVariable UUID orderId, @RequestHeader(CUSTOMER_HEADER) @NotBlank String customerId) {
        return queries.get(orderId, customerId);
    }

    record PlaceOrderRequest(
            @NotNull @Valid Dropoff dropoff,
            @NotEmpty @Size(max = 20) List<@NotNull @Valid Item> items,
            @NotBlank @Size(max = 128) String paymentMethodToken) {
    }

    record Dropoff(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    record Item(@NotBlank @Size(max = 64) String sku, @Min(1) @Max(10) int quantity) {
    }

    record OrderAccepted(UUID orderId, String status) {
    }
}
