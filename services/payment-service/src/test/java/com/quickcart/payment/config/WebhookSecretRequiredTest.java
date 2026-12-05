package com.quickcart.payment.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Regression test: with {@code ${PSP_WEBHOOK_SECRET}} (no default) an unset variable bound as its own literal
 * text, so the app started and used "${PSP_WEBHOOK_SECRET}" as the HMAC key. The real application.yml now
 * says {@code ${PSP_WEBHOOK_SECRET:}} (empty default) and the property is {@code @NotBlank}: startup must fail.
 */
class WebhookSecretRequiredTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PaymentProperties.class)
    static class PropertiesOnly {
    }

    final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())   // loads the real application.yml
            .withUserConfiguration(PropertiesOnly.class);

    @BeforeEach
    void requireUnsetVariable() {
        assumeTrue(System.getenv("PSP_WEBHOOK_SECRET") == null, "PSP_WEBHOOK_SECRET is set in this environment");
    }

    @Test
    void startupFails_whenTheSecretIsNotSet() {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("webhookSecret");
        });
    }

    @Test
    void theSecretComesFromTheVariable_whenSet() {
        runner.withPropertyValues("PSP_WEBHOOK_SECRET=s3cret").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(PaymentProperties.class).webhookSecret()).isEqualTo("s3cret");
        });
    }
}
