package com.quickcart.payment.persistence;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.messaging.MessagingJson;
import com.quickcart.payment.domain.recon.Reconciliation;
import com.quickcart.payment.domain.recon.Reconciliation.LedgerCapture;

@Repository
public class ReconciliationRepository {

    /**
     * A payment and its capture journal, if any. The ledger side of the amount is the PSP_CLEARING debit (what we
     * booked as receivable from the PSP), not payment.amount_minor (what we asked for).
     */
    private static final String CAPTURES = """
            select p.id, p.order_id, p.psp_reference, p.status, p.currency, j.created_at as captured_at,
                   (select sum(l.amount_minor) from ledger_line l
                     where l.journal_entry_id = j.id and l.account_code = 'PSP_CLEARING' and l.direction = 'DEBIT') as cleared
              from payment p
              left join journal_entry j on j.payment_id = p.id
            """;

    private final JdbcTemplate jdbc;
    private final NamedParameterJdbcTemplate named;

    ReconciliationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.named = new NamedParameterJdbcTemplate(jdbc);
    }

    public Map<String, LedgerCapture> capturesByReference(Collection<String> references) {
        Map<String, LedgerCapture> result = new HashMap<>();
        if (references.isEmpty()) {
            return result;
        }
        named.query(CAPTURES + " where p.psp_reference in (:refs)", new MapSqlParameterSource("refs", references),
                (rs, n) -> capture(rs)).forEach(c -> result.put(c.pspReference(), c));
        return result;
    }

    /** Captures journaled during {@code date} (UTC), uses the journal_entry(created_at) index. */
    public List<LedgerCapture> capturesJournaledOn(LocalDate date) {
        return jdbc.query(CAPTURES + " where j.created_at >= ? and j.created_at < ?", (rs, n) -> capture(rs),
                Timestamp.from(date.atStartOfDay(ZoneOffset.UTC).toInstant()),
                Timestamp.from(date.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant()));
    }

    /** One row per settlement date: a re-run replaces the previous result (and says so through updated_at). */
    public void save(UUID id, Reconciliation.Result result) {
        jdbc.update("""
                insert into reconciliation_run (id, settlement_date, status, matched, missing_in_ledger, missing_in_psp,
                                                amount_mismatch, report)
                values (?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                on conflict (settlement_date) do update
                   set status = excluded.status, matched = excluded.matched, missing_in_ledger = excluded.missing_in_ledger,
                       missing_in_psp = excluded.missing_in_psp, amount_mismatch = excluded.amount_mismatch,
                       report = excluded.report, updated_at = now()
                """, id, Date.valueOf(result.date()), result.status().name(), result.matched(),
                (int) result.count(Reconciliation.Kind.MISSING_IN_LEDGER),
                (int) result.count(Reconciliation.Kind.MISSING_IN_PSP),
                (int) result.count(Reconciliation.Kind.AMOUNT_MISMATCH),
                MessagingJson.MAPPER.writeValueAsString(result.discrepancies()));
    }

    public Optional<StoredRun> find(LocalDate date) {
        return jdbc.query("select * from reconciliation_run where settlement_date = ?", (rs, n) -> new StoredRun(
                rs.getObject("settlement_date", LocalDate.class), rs.getString("status"), rs.getInt("matched"),
                rs.getInt("missing_in_ledger"), rs.getInt("missing_in_psp"), rs.getInt("amount_mismatch"),
                List.of(MessagingJson.MAPPER.readValue(rs.getString("report"), Reconciliation.Item[].class)),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant()),
                Date.valueOf(date)).stream().findFirst();
    }

    private static LedgerCapture capture(ResultSet rs) throws SQLException {
        Timestamp at = rs.getTimestamp("captured_at");
        long cleared = rs.getLong("cleared");
        Long ledgerAmount = rs.wasNull() ? null : cleared;
        return new LedgerCapture(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class),
                rs.getString("psp_reference"), rs.getString("status"), rs.getString("currency"),
                ledgerAmount, at == null ? null : at.toInstant());
    }

    public record StoredRun(LocalDate settlementDate, String status, int matched, int missingInLedger, int missingInPsp,
            int amountMismatch, List<Reconciliation.Item> discrepancies, java.time.Instant createdAt,
            java.time.Instant updatedAt) {
    }
}
