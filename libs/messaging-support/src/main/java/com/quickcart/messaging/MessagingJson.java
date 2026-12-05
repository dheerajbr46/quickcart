package com.quickcart.messaging;

import tools.jackson.databind.json.JsonMapper;

/**
 * The one mapper used for the wire format. It is deliberately independent of each service's
 * Jackson settings, so a service-level config change cannot alter what goes onto Kafka.
 */
public final class MessagingJson {

    public static final JsonMapper MAPPER = JsonMapper.builder().build();

    private MessagingJson() {
    }
}
