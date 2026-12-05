package com.quickcart.ridersimulator.sim;

import java.util.Optional;
import java.util.UUID;

/**
 * The rider app's view of dispatch-service. {@code true} = 2xx; {@code false} = rejected (4xx: wrong state,
 * offer expired, order cancelled); {@link DispatchUnavailableException} = network error or 5xx, try again later.
 */
public interface DispatchApi {

    boolean online(UUID riderId);

    boolean offline(UUID riderId);

    Optional<Offer> offer(UUID riderId);

    boolean accept(UUID riderId, UUID orderId);

    boolean decline(UUID riderId, UUID orderId);

    boolean pickup(UUID riderId, UUID orderId);

    boolean deliver(UUID riderId, UUID orderId);
}
