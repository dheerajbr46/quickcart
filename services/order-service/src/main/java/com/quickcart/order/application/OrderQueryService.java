package com.quickcart.order.application;

import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.quickcart.order.application.OrderExceptions.OrderNotFound;
import com.quickcart.order.persistence.OrderRepository;
import com.quickcart.order.persistence.OrderRepository.OrderSummary;
import com.quickcart.order.persistence.OrderRepository.OrderView;

@Service
public class OrderQueryService {

    private final OrderRepository orders;

    OrderQueryService(OrderRepository orders) {
        this.orders = orders;
    }

    /**
     * @param customerId the caller, or {@code null} for ops (any order). Another customer's order is reported as
     *                   not found, so ids cannot be probed.
     */
    public OrderView get(UUID orderId, String customerId) {
        return orders.view(orderId).filter(order -> customerId == null || order.customerId().equals(customerId))
                .orElseThrow(() -> new OrderNotFound(orderId));
    }

    /** @param customerId {@code null} lists every customer's orders (ops only; the controller enforces it) */
    public List<OrderSummary> list(String customerId, int page, int size) {
        return orders.summaries(customerId, page * size, size);
    }
}
