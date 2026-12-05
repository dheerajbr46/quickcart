package com.quickcart.web.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * @param allowQueryToken accept {@code ?access_token=} on GET requests. Only for EventSource (SSE), which cannot
 *                        send headers; the token then shows up in access logs, so it stays off elsewhere.
 */
@ConfigurationProperties("quickcart.security")
public record QuickcartSecurityProperties(@DefaultValue("false") boolean allowQueryToken) {
}
