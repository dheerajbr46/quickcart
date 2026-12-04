package com.quickcart.contracts;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.UUID;

/** Command on dispatch.commands: compensation; drop any offer or assignment. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CancelAssignment(
        UUID orderId,
        String reason) {
}
