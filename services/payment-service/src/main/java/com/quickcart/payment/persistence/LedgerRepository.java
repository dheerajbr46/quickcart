package com.quickcart.payment.persistence;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.quickcart.payment.domain.ledger.JournalEntry;
import com.quickcart.payment.domain.ledger.LedgerLine;

@Repository
public class LedgerRepository {

    private final JdbcTemplate jdbc;

    LedgerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Inside the caller's transaction. Merchant accounts are created on first use. */
    public void post(JournalEntry entry) {
        jdbc.update("insert into journal_entry (id, payment_id, description) values (?, ?, ?)",
                entry.id(), entry.paymentId(), entry.description());
        for (LedgerLine line : entry.lines()) {
            if (line.accountCode().startsWith("MERCHANT_PAYABLE:")) {
                jdbc.update("insert into ledger_account (code, type) values (?, 'LIABILITY') on conflict do nothing",
                        line.accountCode());
            }
            jdbc.update("insert into ledger_line (journal_entry_id, account_code, direction, amount_minor) values (?, ?, ?, ?)",
                    entry.id(), line.accountCode(), line.direction().name(), line.amountMinor());
        }
    }

    /** Balance on each account's normal side: debit-normal for assets, credit-normal otherwise. */
    public List<AccountBalance> balances() {
        return jdbc.query("""
                select a.code, a.type,
                       coalesce(sum(l.amount_minor) filter (where l.direction = 'DEBIT'), 0)  as debits,
                       coalesce(sum(l.amount_minor) filter (where l.direction = 'CREDIT'), 0) as credits
                  from ledger_account a left join ledger_line l on l.account_code = a.code
                 group by a.code, a.type
                 order by a.code
                """, (rs, n) -> {
                    long debits = rs.getLong("debits");
                    long credits = rs.getLong("credits");
                    String type = rs.getString("type");
                    return new AccountBalance(rs.getString("code"), type, debits, credits,
                            "ASSET".equals(type) ? debits - credits : credits - debits);
                });
    }

    /** Should always be 0: the deferred trigger rejects unbalanced entries at commit. */
    public int unbalancedEntries() {
        return jdbc.queryForObject("""
                select count(*) from (
                  select journal_entry_id
                    from ledger_line
                   group by journal_entry_id
                  having sum(case when direction = 'DEBIT' then amount_minor else -amount_minor end) <> 0) unbalanced
                """, Integer.class);
    }

    public record AccountBalance(String code, String type, long debitsMinor, long creditsMinor, long balanceMinor) {
    }
}
