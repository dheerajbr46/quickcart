package com.quickcart.mockpsp.chaos;

import java.util.concurrent.atomic.AtomicReference;
import java.util.random.RandomGenerator;

import org.springframework.stereotype.Component;

import com.quickcart.mockpsp.config.PspProperties;

/** Current failure-injection settings: start from config, changeable at runtime via /admin/chaos. */
@Component
public class Chaos {

    private final AtomicReference<PspProperties.Chaos> settings;
    private final RandomGenerator random;

    Chaos(PspProperties properties, RandomGenerator random) {
        this.settings = new AtomicReference<>(properties.chaos());
        this.random = random;
    }

    public PspProperties.Chaos settings() {
        return settings.get();
    }

    public void update(PspProperties.Chaos next) {
        settings.set(next);
    }

    public boolean decline() {
        return hit(settings().declineRate());
    }

    public boolean error() {
        return hit(settings().errorRate());
    }

    public boolean timeout() {
        return hit(settings().timeoutRate());
    }

    public boolean duplicateWebhook() {
        return hit(settings().duplicateWebhookRate());
    }

    public long latencyMs() {
        PspProperties.Chaos chaos = settings();
        return chaos.latencyMaxMs() == 0 ? 0 : random.nextLong(chaos.latencyMinMs(), chaos.latencyMaxMs() + 1L);
    }

    /** Deterministic per reference, so a repeated settlement query drops the same items. */
    public boolean dropFromSettlement(String pspReference) {
        double rate = settings().dropSettlementRate();
        return rate > 0 && (Math.floorMod(pspReference.hashCode(), 10_000) / 10_000.0) < rate;
    }

    private boolean hit(double rate) {
        return rate > 0 && random.nextDouble() < rate;
    }
}
