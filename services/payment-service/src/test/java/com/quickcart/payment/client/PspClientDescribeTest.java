package com.quickcart.payment.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpTimeoutException;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;

/** An unavailable PSP is logged with the root cause, not "I/O error …: null". */
class PspClientDescribeTest {

    @Test
    void namesTheRootCause() {
        var e = new ResourceAccessException("I/O error on POST request: null", new HttpTimeoutException("request timed out"));
        assertThat(PspClient.describe(e)).isEqualTo("HttpTimeoutException: request timed out");
    }

    @Test
    void rootCauseWithoutMessage_isJustItsType() {
        var e = new ResourceAccessException("I/O error on POST request: null", new java.io.IOException());
        assertThat(PspClient.describe(e)).isEqualTo("IOException");
    }

    @Test
    void noCause_keepsTheMessage() {
        assertThat(PspClient.describe(new ResourceAccessException("connection refused"))).isEqualTo("connection refused");
    }
}
