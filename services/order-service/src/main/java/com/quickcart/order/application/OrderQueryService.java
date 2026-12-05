package com.quickcart.order.application;

import java.util.UUID;

import org.springframework.stereotype.Service;

import com.quickcart.order.application.OrderExceptions.OrderNotFound;
import com.quickcart.order.persistence.OrderRepository;
import com.quickcart.order.persistence.OrderRepository.OrderView;

@Service
public class OrderQueryService {

    private final OrderRepository orders;

    OrderQueryService(OrderRepository orders) {
        this.orders = orders;
    }

    /** Another customer's order is reported as not found, so ids cannot be probed. */
    public OrderView get(UUID orderId, String customerId) {
        return orders.view(orderId).filter(order -> order.customerId().equals(customerId))
                .orElseThrow(() -> new OrderNotFound(orderId));
    }
}
