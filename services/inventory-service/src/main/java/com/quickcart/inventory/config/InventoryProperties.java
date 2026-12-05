package com.quickcart.inventory.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("quickcart.inventory")
public record InventoryProperties(
        @DefaultValue("30s") Duration catalogCacheTtl,
        @DefaultValue("30s") Duration storeCacheTtl) {
}
