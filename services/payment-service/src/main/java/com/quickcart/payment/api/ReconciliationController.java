package com.quickcart.payment.api;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.payment.application.ReconciliationService;
import com.quickcart.payment.domain.recon.Reconciliation;
import com.quickcart.payment.persistence.ReconciliationRepository.StoredRun;

/** Ops/admin (the shared {@code /admin/**} rule). */
@RestController
class ReconciliationController {

    private final ReconciliationService reconciliation;
    private final Clock clock;

    ReconciliationController(ReconciliationService reconciliation, Clock clock) {
        this.reconciliation = reconciliation;
        this.clock = clock;
    }

    /** Runs (or re-runs) the reconciliation of one UTC day now. Today is allowed: a partial, preliminary run. */
    @PostMapping("/admin/reconciliation")
    RunView run(@RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        if (date.isAfter(LocalDate.now(clock.withZone(ZoneOffset.UTC)))) {
            throw new IllegalArgumentException("Cannot reconcile a future date: " + date);
        }
        Reconciliation.Result result = reconciliation.run(date);
        return new RunView(date, result.status().name(), result.matched(),
                result.count(Reconciliation.Kind.MISSING_IN_LEDGER), result.count(Reconciliation.Kind.MISSING_IN_PSP),
                result.count(Reconciliation.Kind.AMOUNT_MISMATCH), result.discrepancies());
    }

    @GetMapping("/admin/reconciliation/{date}")
    StoredRun get(@PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return reconciliation.find(date).orElseThrow(() -> new RunNotFoundException(date));
    }

    record RunView(LocalDate settlementDate, String status, int matched, long missingInLedger, long missingInPsp,
            long amountMismatch, List<Reconciliation.Item> discrepancies) {
    }

    static class RunNotFoundException extends RuntimeException {
        RunNotFoundException(LocalDate date) {
            super("No reconciliation run for " + date);
        }
    }
}
