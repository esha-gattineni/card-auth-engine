package com.cardauth.engine.statements;

import com.cardauth.engine.error.ApiException;
import com.cardauth.engine.error.NotFoundException;
import com.cardauth.engine.statements.Statement.CategorySpend;
import com.cardauth.engine.statements.Statement.Line;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Monthly statements, worked out from the ledger each time. There is no statements table that
 * could disagree with it.
 */
@Service
public class StatementService {

    static final int MAX_LINES_ON_SCREEN = 500;

    /**
     * One row per ledger transaction that changed the company's total (available + held).
     * Holds and releases move money between the two and add up to zero, so they drop out,
     * except when the bank fronted money during an outage.
     */
    private static final String LINES = """
            WITH moves AS (
              SELECT t.id, t.kind, t.reference_id, t.created_at, max(e.id) AS seq, sum(e.amount_minor)::bigint AS amount
                FROM ledger_entries e
                JOIN accounts acc ON acc.id = e.account_id AND acc.company_id = :companyId
                JOIN ledger_transactions t ON t.id = e.transaction_id
               WHERE t.created_at >= :from AND t.created_at < :to
               GROUP BY t.id
              HAVING sum(e.amount_minor) <> 0
            )
            SELECT m.created_at, m.kind, m.amount,
                   (:opening + sum(m.amount) OVER (ORDER BY m.created_at, m.seq))::bigint AS balance,
                   COALESCE(a.merchant_name, da.merchant_name, y.name) AS who,
                   COALESCE(c.last4, dc.last4) AS card_last4,
                   y.account_last4, p.memo
              FROM moves m
              LEFT JOIN authorizations a  ON a.id = m.reference_id
              LEFT JOIN cards c           ON c.id = a.card_id
              LEFT JOIN disputes d        ON d.id = m.reference_id
              LEFT JOIN authorizations da ON da.id = d.authorization_id
              LEFT JOIN cards dc          ON dc.id = da.card_id
              LEFT JOIN bank_payments p   ON p.id = m.reference_id
              LEFT JOIN payees y          ON y.id = p.payee_id
            """;

    private record Company(String name, String currency, long balanceNow, OffsetDateTime firstActivity) {
    }

    private final JdbcClient jdbc;

    public StatementService(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Repeatable read: every query sees the same instant, so the numbers agree even while swipes come in. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Statement statement(UUID companyId, YearMonth month) {
        return build(companyId, month, MAX_LINES_ON_SCREEN);
    }

    /** Every line of the month, oldest first, ready for a spreadsheet. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String csv(UUID companyId, YearMonth month) {
        Statement s = build(companyId, month, Integer.MAX_VALUE);
        StringBuilder csv = new StringBuilder("date_utc,description,detail,amount,balance\r\n");
        csv.append(month.atDay(1)).append(",Opening balance,,,").append(decimal(s.openingMinor())).append("\r\n");
        for (Line line : s.lines().reversed()) {
            csv.append(line.at().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime().withNano(0)).append(',')
                    .append(cell(line.description())).append(',')
                    .append(cell(line.detail())).append(',')
                    .append(decimal(line.amountMinor())).append(',')
                    .append(decimal(line.balanceMinor())).append("\r\n");
        }
        return csv.append(",Closing balance,,,").append(decimal(s.closingMinor())).append("\r\n").toString();
    }

    private Statement build(UUID companyId, YearMonth month, int maxLines) {
        YearMonth now = YearMonth.now(ZoneOffset.UTC);
        if (month.isAfter(now)) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "month_not_started", "That month hasn't started yet");
        }
        Company company = company(companyId);
        OffsetDateTime from = month.atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        OffsetDateTime to = month.plusMonths(1).atDay(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        long opening = balanceBefore(companyId, from);
        long closing = balanceBefore(companyId, to);

        List<Line> newestFirst = jdbc.sql(LINES + " ORDER BY m.created_at DESC, m.seq DESC")
                .param("companyId", companyId)
                .param("from", from)
                .param("to", to)
                .param("opening", opening)
                .query((rs, row) -> line(
                        rs.getObject("created_at", OffsetDateTime.class), rs.getString("kind"), rs.getLong("amount"),
                        rs.getLong("balance"), rs.getString("who"), rs.getString("card_last4"),
                        rs.getString("account_last4"), rs.getString("memo")))
                .list();
        long in = 0;
        long out = 0;
        for (Line line : newestFirst) {
            in += Math.max(0, line.amountMinor());
            out -= Math.min(0, line.amountMinor());
        }
        boolean matches = opening + in - out == closing && (!month.equals(now) || closing == company.balanceNow());

        YearMonth first = company.firstActivity() == null ? now
                : YearMonth.from(company.firstActivity().withOffsetSameInstant(ZoneOffset.UTC));
        return new Statement(companyId, company.name(), month.toString(), first.toString(), company.currency(),
                opening, in, out, closing, matches, cardSpend(companyId, from, to), newestFirst.size(),
                newestFirst.subList(0, Math.min(maxLines, newestFirst.size())));
    }

    private Company company(UUID companyId) {
        return jdbc.sql("""
                        SELECT b.name, b.currency, b.available_minor + b.held_minor AS balance,
                               (SELECT min(e.created_at) FROM ledger_entries e
                                  JOIN accounts a ON a.id = e.account_id
                                 WHERE a.company_id = b.company_id) AS first_activity
                          FROM company_balances b
                         WHERE b.company_id = :companyId
                        """)
                .param("companyId", companyId)
                .query((rs, row) -> new Company(rs.getString("name"), rs.getString("currency"), rs.getLong("balance"),
                        rs.getObject("first_activity", OffsetDateTime.class)))
                .optional()
                .orElseThrow(() -> new NotFoundException("company", companyId));
    }

    private long balanceBefore(UUID companyId, OffsetDateTime moment) {
        return jdbc.sql("""
                        SELECT COALESCE(sum(e.amount_minor), 0)
                          FROM ledger_entries e
                          JOIN accounts a ON a.id = e.account_id
                         WHERE a.company_id = :companyId AND e.created_at < :moment
                        """)
                .param("companyId", companyId)
                .param("moment", moment)
                .query(Long.class)
                .single();
    }

    private List<CategorySpend> cardSpend(UUID companyId, OffsetDateTime from, OffsetDateTime to) {
        return jdbc.sql("""
                        SELECT a.mcc, sum(cap.amount_minor)::bigint AS amount, count(*)::int AS charges
                          FROM captures cap
                          JOIN authorizations a ON a.id = cap.authorization_id
                          JOIN cards c ON c.id = a.card_id
                         WHERE c.company_id = :companyId AND cap.created_at >= :from AND cap.created_at < :to
                         GROUP BY a.mcc
                         ORDER BY amount DESC, a.mcc
                        """)
                .param("companyId", companyId)
                .param("from", from)
                .param("to", to)
                .query((rs, row) -> new CategorySpend(rs.getString("mcc"), rs.getLong("amount"), rs.getInt("charges")))
                .list();
    }

    private static Line line(OffsetDateTime at, String kind, long amount, long balance, String who,
                             String cardLast4, String accountLast4, String memo) {
        String description = switch (kind) {
            case "funding" -> "Top-up";
            case "capture" -> who;
            case "refund" -> "Refund from " + who;
            case "payment" -> "Bank payment to " + who;
            case "payment_returned" -> "Returned bank payment to " + who;
            case "dispute_credit" -> "Temporary credit, disputed charge at " + who;
            case "dispute_lost" -> "Dispute lost, credit taken back: " + who;
            case "auth_hold" -> "Fronted by the bank during an outage: " + who;
            case "hold_release" -> "Fronted money given back: " + who;
            default -> kind;
        };
        String detail = cardLast4 != null ? "Card " + cardLast4
                : accountLast4 == null ? null
                : "Account " + accountLast4 + (memo == null ? "" : ", " + memo);
        return new Line(at, kind, description, detail, amount, balance);
    }

    /** Cents to "12.34" with whole-number math. */
    static String decimal(long cents) {
        long abs = Math.abs(cents);
        return (cents < 0 ? "-" : "") + abs / 100 + "." + (abs % 100 < 10 ? "0" : "") + abs % 100;
    }

    /**
     * Quotes a text cell. Merchant names come from outside, and a spreadsheet would run one that
     * starts with "=" as a formula, so those get a leading apostrophe.
     */
    static String cell(String text) {
        if (text == null) {
            return "";
        }
        String safe = !text.isEmpty() && "=+-@\t\r".indexOf(text.charAt(0)) >= 0 ? "'" + text : text;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }
}
