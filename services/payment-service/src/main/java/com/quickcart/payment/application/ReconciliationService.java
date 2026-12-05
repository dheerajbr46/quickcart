package com.quickcart.payment.application;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.quickcart.messaging.Ids;
import com.quickcart.payment.client.PspClient;
import com.quickcart.payment.domain.recon.Reconciliation;
import com.quickcart.payment.domain.recon.Reconciliation.Kind;
import com.quickcart.payment.domain.recon.Reconciliation.SettlementLine;
import com.quickcart.payment.persistence.ReconciliationRepository;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Compares the PSP's settlement for a day with our ledger and stores the report. Read-only towards payments: a
 * discrepancy is for a human (or a later automated fix) to resolve, never silently "corrected".
 */
@Service
public class ReconciliationService {

    private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

    private final PspClient psp;
    private final ReconciliationRepository runs;
    private final Clock clock;
    /** Discrepancies found by the latest run, per kind: alert on > 0. */
    private final Map<Kind, AtomicLong> latest = new EnumMap<>(Kind.class);

    ReconciliationService(PspClient psp, ReconciliationRepository runs, Clock clock, MeterRegistry meters) {
        this.psp = psp;
        this.runs = runs;
        this.clock = clock;
        for (Kind kind : Kind.values()) {
            if (kind != Kind.MATCHED) {
                AtomicLong value = new AtomicLong();
                latest.put(kind, value);
                Gauge.builder("quickcart.recon.discrepancies", value, AtomicLong::get).tag("kind", kind.name())
                        .description("Discrepancies in the latest reconciliation run").register(meters);
            }
        }
    }

    /** Yesterday (UTC), at 02:30 UTC: the PSP has closed the day and late webhooks have arrived. */
    @Scheduled(cron = "${quickcart.payment.reconciliation.cron:0 30 2 * * *}", zone = "UTC")
    void nightly() {
        LocalDate yesterday = LocalDate.now(clock.withZone(ZoneOffset.UTC)).minusDays(1);
        try {
            run(yesterday);
        } catch (RuntimeException e) {
            log.error("Reconciliation for {} failed; run it again with POST /admin/reconciliation?date={}", yesterday,
                    yesterday, e);
        }
    }

    /** Safe to repeat (same date → same row, replaced). Running it on two instances at once is harmless for the same reason. */
    public Reconciliation.Result run(LocalDate date) {
        var settled = psp.settlements(date);
        Set<String> dayBefore = psp.settlements(date.minusDays(1)).stream().map(SettlementLine::pspReference)
                .collect(Collectors.toSet());
        var result = Reconciliation.compare(date, settled, dayBefore,
                runs.capturesByReference(settled.stream().map(SettlementLine::pspReference).toList()),
                runs.capturesJournaledOn(date));
        runs.save(Ids.newId(), result);
        latest.forEach((kind, value) -> value.set(result.count(kind)));
        if (result.discrepancies().isEmpty()) {
            log.info("Reconciliation {}: {} matched, clean", date, result.matched());
        } else {
            log.warn("Reconciliation {}: {} matched, {} discrepancies: {}", date, result.matched(),
                    result.discrepancies().size(), result.discrepancies());
        }
        return result;
    }

    public java.util.Optional<ReconciliationRepository.StoredRun> find(LocalDate date) {
        return runs.find(date);
    }
}
