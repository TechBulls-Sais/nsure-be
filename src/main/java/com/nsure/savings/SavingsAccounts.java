package com.nsure.savings;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Policy savings accounts for savings (endowment) policies (RFP-ENDOW, RFP-INVEST, FR-226–235 minimal scope). Each
 * in-force policy of a product with a savings rule ({@code sav_product_rule}) has one account:
 * <ul>
 * <li>contributions: the product's allocation percentage of every premium received (a reversed premium reverses its
 * allocation);</li>
 * <li>declared interest, credited monthly at the annual rate declared for that month, and declared annual bonuses,
 * credited once the bonus year has ended — each rate proposed by one person and approved by another;</li>
 * <li>partial withdrawals within the product's limits, requested by one person and approved and paid by another;</li>
 * <li>surrender (the account less the surrender charge) and maturity (the sum assured or the account, whichever is more)
 * through the contractual benefit process, which closes the account when paid;</li>
 * <li>a statement for any period, and the evidence chain for every request and decision.</li>
 * </ul>
 * There is no unit pricing, fund switching or investment manager interface: those need an investment administration
 * platform (decision D01 scope). Rates and limits seeded are DEMO DEFAULTS.
 */
@Service
public class SavingsAccounts {

    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";
    static final String POSTED = "POSTED";
    static final String PENDING = "PENDING";
    static final String REJECTED = "REJECTED";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal TWELVE = BigDecimal.valueOf(12);

    public record Valuation(BigDecimal amount, String basis) {
    }

    public record Transaction(String ref, String type, BigDecimal amount, BigDecimal balanceAfter, LocalDate effectiveDate,
            String sourceRef, BigDecimal ratePercent, String reason, String status, String requestedBy,
            LocalDateTime requestedAt, String decidedBy, LocalDateTime decidedAt, String decisionNote,
            String paymentReference) {
    }

    public record Account(String ref, String policyRef, String product, String customerRef, String customerName,
            String status, LocalDate openedOn, LocalDate closedOn, BigDecimal balance, BigDecimal contributions,
            BigDecimal interest, BigDecimal bonuses, BigDecimal withdrawals, LocalDate interestTo,
            BigDecimal allocationPercent, BigDecimal sumAssured, Integer termYears, String policyStatus,
            List<Transaction> transactions, List<String> notes) {
    }

    public record Statement(String accountRef, String policyRef, String customerName, String product, LocalDate from,
            LocalDate to, BigDecimal openingBalance, BigDecimal closingBalance, Map<String, BigDecimal> totals,
            List<Transaction> lines, LocalDateTime producedAt, String producedBy) {
    }

    public record Declaration(Long id, String product, String rateType, LocalDate periodFrom, LocalDate periodTo,
            BigDecimal annualRatePercent, String status, String reason, String proposedBy, LocalDateTime proposedAt,
            String decidedBy, LocalDateTime decidedAt, String decisionNote) {
    }

    public record RunResult(int opened, int contributions, int interestCredits, int bonusCredits, List<String> notes) {
    }

    private final JdbcTemplate jdbc;
    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain evidence;
    private final Outbox outbox;
    private final com.nsure.portfolio.ReferenceNumbers numbers;

    public SavingsAccounts(JdbcTemplate jdbc, EntityManager em, PlatformSecurityContext security, EvidenceChain evidence,
            Outbox outbox, com.nsure.portfolio.ReferenceNumbers numbers) {
        this.jdbc = jdbc;
        this.em = em;
        this.security = security;
        this.evidence = evidence;
        this.outbox = outbox;
        this.numbers = numbers;
    }

    // ── reads ────────────────────────────────────────────────────────────────────────────────────

    public boolean hasAccount(String policyRef) {
        Integer n = jdbc.queryForObject("select count(*) from sav_account where policy_ref = ? and status = 'OPEN'",
                Integer.class, policyRef);
        return n != null && n > 0;
    }

    @Transactional(readOnly = true)
    public List<Account> accounts() {
        user("READ_SERVICING");
        List<Account> out = new ArrayList<>();
        for (Map<String, Object> row : jdbc.queryForList("select policy_ref from sav_account order by id desc")) {
            out.add(account(String.valueOf(row.get("policy_ref")), false));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Account account(String policyRef) {
        user("READ_SERVICING");
        return account(policyRef, true);
    }

    /** The savings rules of each savings product. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> rules() {
        user("READ_SERVICING");
        return jdbc.queryForList("select product, allocation_percent allocationPercent, withdrawal_after_months"
                + " withdrawalAfterMonths, max_withdrawal_percent maxWithdrawalPercent, min_balance minBalance,"
                + " surrender_after_months surrenderAfterMonths, note from sav_product_rule order by product");
    }

    /** A statement of the account between two dates (inclusive); the whole account when none are given. */
    @Transactional(readOnly = true)
    public Statement statement(String policyRef, LocalDate from, LocalDate to) {
        AppUser user = user("READ_SERVICING");
        Map<String, Object> a = accountRow(policyRef);
        String ref = (String) a.get("account_ref");
        LocalDate start = from == null ? date(a.get("opened_on")) : from;
        LocalDate end = to == null ? com.nsure.common.BusinessTime.today() : to;
        if (end.isBefore(start)) {
            throw new IllegalArgumentException("The statement period ends before it starts.");
        }
        BigDecimal opening = balanceAt(ref, start.minusDays(1));
        List<Transaction> lines = transactions(ref).stream().filter(t -> POSTED.equals(t.status()))
                .filter(t -> !t.effectiveDate().isBefore(start) && !t.effectiveDate().isAfter(end)).toList();
        Map<String, BigDecimal> totals = new LinkedHashMap<>();
        for (Transaction t : lines) {
            totals.merge(t.type(), t.amount(), BigDecimal::add);
        }
        BigDecimal closing = balanceAt(ref, end);
        evidence.record(user.getUsername(), "Produced savings statement", "SavingsAccount", ref,
                policyRef + " " + start + " to " + end);
        return new Statement(ref, policyRef, (String) a.get("customer_name"), (String) a.get("product"), start, end,
                opening, closing, totals, lines, LocalDateTime.now().withNano(0), user.getUsername());
    }

    // ── the savings run: open, allocate, credit ─────────────────────────────────────────────────

    @Transactional
    public RunResult run() {
        return run(user("MANAGE_SERVICING").getUsername());
    }

    /**
     * Opens an account for every in-force savings policy without one, allocates every premium received (and reverses
     * the allocation of a reversed one), credits the declared interest for each whole month and the declared bonus for
     * each ended bonus year. Running it again credits nothing twice.
     */
    @Transactional
    public RunResult run(String actor) {
        int opened = 0;
        int contributions = 0;
        int interest = 0;
        int bonuses = 0;
        List<String> notes = new ArrayList<>();
        LocalDate today = com.nsure.common.BusinessTime.today();
        for (Map<String, Object> rule : jdbc.queryForList("select * from sav_product_rule")) {
            String product = (String) rule.get("product");
            BigDecimal allocation = dec(rule.get("allocation_percent"));
            for (InsurancePolicy policy : em.createQuery("select p from InsurancePolicy p where p.product = :product"
                            + " and p.coverStartDate is not null and p.status in :s order by p.id", InsurancePolicy.class)
                    .setParameter("product", product).setParameter("s", PolicyWorkflow.IN_FORCE).getResultList()) {
                if (jdbc.queryForObject("select count(*) from sav_account where policy_ref = ?", Integer.class,
                        policy.getRef()) == 0) {
                    open(policy, allocation, actor);
                    opened++;
                }
                Map<String, Object> a = accountRow(policy.getRef());
                if (!OPEN.equals(a.get("status"))) {
                    continue;
                }
                String ref = (String) a.get("account_ref");
                contributions += allocate(policy, ref, dec(a.get("allocation_percent")), actor);
                int[] credited = credit(product, ref, date(a.get("opened_on")), today, actor, notes);
                interest += credited[0];
                bonuses += credited[1];
                refreshTotals(ref);
            }
        }
        if (opened + contributions + interest + bonuses > 0) {
            evidence.record(actor, "Ran savings allocation and crediting", "SavingsAccount", "RUN",
                    opened + " opened, " + contributions + " contributions, " + interest + " interest and " + bonuses
                            + " bonus credits");
        }
        return new RunResult(opened, contributions, interest, bonuses, notes.stream().distinct().toList());
    }

    private void open(InsurancePolicy policy, BigDecimal allocation, String actor) {
        String ref = numbers.next("SAV-", 6, () -> 0L);
        jdbc.update("insert into sav_account (account_ref, policy_ref, product, customer_ref, customer_name, status,"
                + " opened_on, allocation_percent, balance, contributions, interest, bonuses, withdrawals, created_by,"
                + " created_at) values (?, ?, ?, ?, ?, 'OPEN', ?, ?, 0, 0, 0, 0, 0, ?, ?)", ref, policy.getRef(),
                policy.getProduct(), policy.getCustomerRef(), policy.getCustomerName(),
                Date.valueOf(policy.getCoverStartDate()), allocation, actor, Timestamp.valueOf(LocalDateTime.now()));
        evidence.record(actor, "Opened savings account", "SavingsAccount", ref, policy.getRef() + " from "
                + policy.getCoverStartDate() + ", " + allocation.stripTrailingZeros().toPlainString()
                + "% of each premium allocated");
    }

    /** Allocates every premium received and not yet allocated; reverses the allocation of a reversed premium. */
    private int allocate(InsurancePolicy policy, String ref, BigDecimal allocation, String actor) {
        int posted = 0;
        for (Map<String, Object> p : jdbc.queryForList("select id, amount, status, period_start from premium_payment"
                + " where policy_ref = ? order by period_start, id", policy.getRef())) {
            String source = "PP-" + p.get("id");
            BigDecimal share = dec(p.get("amount")).multiply(allocation).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            LocalDate on = date(p.get("period_start"));
            boolean allocated = exists(ref, "CONTRIBUTION", source);
            if (!allocated && ("SUCCESSFUL".equals(p.get("status")) || "REVERSED".equals(p.get("status")))) {
                post(ref, policy.getRef(), "CONTRIBUTION", share, on, source, null, allocation.stripTrailingZeros()
                        .toPlainString() + "% of premium " + Money.text(dec(p.get("amount"))), actor);
                posted++;
                allocated = true;
            }
            if (allocated && "REVERSED".equals(p.get("status")) && !exists(ref, "CONTRIBUTION_REVERSED", source)) {
                post(ref, policy.getRef(), "CONTRIBUTION_REVERSED", share.negate(), com.nsure.common.BusinessTime.today(),
                        source, null, "Premium " + source + " was reversed", actor);
                posted++;
            }
        }
        return posted;
    }

    /** {interest credits, bonus credits} posted: whole months to last month end, ended bonus years. */
    private int[] credit(String product, String ref, LocalDate openedOn, LocalDate today, String actor,
            List<String> notes) {
        int interest = 0;
        YearMonth month = YearMonth.from(openedOn);
        YearMonth last = YearMonth.from(today).minusMonths(1);
        while (!month.isAfter(last)) {
            LocalDate end = month.atEndOfMonth();
            String source = "INT-" + month;
            if (!exists(ref, "INTEREST", source)) {
                BigDecimal rate = declared(product, "INTEREST", end);
                if (rate == null) {
                    notes.add("No approved interest rate is declared for " + month + " (" + product + "): crediting"
                            + " stops there until one is.");
                    break;
                }
                BigDecimal base = balanceAt(ref, end);
                BigDecimal amount = base.multiply(rate).divide(HUNDRED, 10, RoundingMode.HALF_UP)
                        .divide(TWELVE, 2, RoundingMode.HALF_UP);
                if (amount.signum() > 0) {
                    post(ref, null, "INTEREST", amount, end, source, rate, rate.stripTrailingZeros().toPlainString()
                            + "% a year for " + month + " on " + Money.text(base), actor);
                    interest++;
                }
                jdbc.update("update sav_account set interest_to = ? where account_ref = ?", Date.valueOf(end), ref);
            }
            month = month.plusMonths(1);
        }
        int bonus = 0;
        for (Map<String, Object> d : jdbc.queryForList("select period_from, period_to, annual_rate_percent from"
                + " sav_declared_rate where product = ? and rate_type = 'BONUS' and status = 'APPROVED' and period_to < ?"
                + " and period_to >= ? order by period_to", product, Date.valueOf(today), Date.valueOf(openedOn))) {
            LocalDate end = date(d.get("period_to"));
            String source = "BON-" + end;
            if (exists(ref, "BONUS", source)) {
                continue;
            }
            BigDecimal rate = dec(d.get("annual_rate_percent"));
            BigDecimal base = balanceAt(ref, end);
            BigDecimal amount = base.multiply(rate).divide(HUNDRED, 2, RoundingMode.HALF_UP);
            if (amount.signum() > 0) {
                post(ref, null, "BONUS", amount, end, source, rate, "Declared bonus " + rate.stripTrailingZeros()
                        .toPlainString() + "% for the year to " + end + " on " + Money.text(base), actor);
                bonus++;
            }
        }
        return new int[] {interest, bonus};
    }

    private BigDecimal declared(String product, String type, LocalDate on) {
        List<BigDecimal> rates = jdbc.queryForList("select annual_rate_percent from sav_declared_rate where product = ?"
                + " and rate_type = ? and status = 'APPROVED' and period_from <= ? and period_to >= ? order by id desc",
                BigDecimal.class, product, type, Date.valueOf(on), Date.valueOf(on));
        return rates.isEmpty() ? null : rates.get(0);
    }

    // ── withdrawals ─────────────────────────────────────────────────────────────────────────────

    /** {amount, reason}: a partial withdrawal, within the product's limits, for another person to approve and pay. */
    @Transactional
    public Transaction requestWithdrawal(String policyRef, JsonNode body) {
        AppUser user = user("MANAGE_SERVICING");
        Map<String, Object> a = accountRow(policyRef);
        if (!OPEN.equals(a.get("status"))) {
            throw new ConflictException("The savings account of " + policyRef + " is closed.");
        }
        String ref = (String) a.get("account_ref");
        BigDecimal amount = money(body, "amount");
        String reason = text(body, "reason", 300);
        if (amount.signum() <= 0) {
            throw new com.nsure.common.exception.InvalidFieldException("amount", "The amount must be above zero.");
        }
        if (jdbc.queryForObject("select count(*) from sav_transaction where account_ref = ? and status = 'PENDING'",
                Integer.class, ref) > 0) {
            throw new ConflictException(policyRef + " already has a withdrawal awaiting approval.");
        }
        Map<String, Object> rule = jdbc.queryForMap("select * from sav_product_rule where product = ?", a.get("product"));
        InsurancePolicy policy = policy(policyRef);
        long months = ChronoUnit.MONTHS.between(policy.getCoverStartDate(), com.nsure.common.BusinessTime.today());
        int after = ((Number) rule.get("withdrawal_after_months")).intValue();
        if (months < after) {
            throw new IllegalArgumentException("Withdrawals are available after " + after + " months in force; " + policyRef
                    + " has " + months + ".");
        }
        BigDecimal balance = balanceAt(ref, null);
        BigDecimal most = balance.multiply(dec(rule.get("max_withdrawal_percent"))).divide(HUNDRED, 2, RoundingMode.DOWN);
        BigDecimal minimum = dec(rule.get("min_balance"));
        if (amount.compareTo(most) > 0) {
            throw new IllegalArgumentException("At most " + dec(rule.get("max_withdrawal_percent")).stripTrailingZeros()
                    .toPlainString() + "% of the account (" + Money.display(most) + ") can be withdrawn at once.");
        }
        if (balance.subtract(amount).compareTo(minimum) < 0) {
            throw new IllegalArgumentException("The account must keep at least " + Money.display(minimum)
                    + " after a withdrawal.");
        }
        String txn = numbers.next("SVT-", 6, () -> 0L);
        jdbc.update("insert into sav_transaction (txn_ref, account_ref, policy_ref, txn_type, amount, effective_date,"
                + " source_ref, reason, status, requested_by, requested_at) values (?, ?, ?, 'WITHDRAWAL', ?, ?, ?, ?,"
                + " 'PENDING', ?, ?)", txn, ref, policyRef, amount.negate(), Date.valueOf(com.nsure.common.BusinessTime.today()),
                txn, reason, user.getUsername(), Timestamp.valueOf(LocalDateTime.now()));
        evidence.record(user.getUsername(), "Requested savings withdrawal", "SavingsAccount", ref,
                txn + " " + Money.text(amount) + ": " + reason);
        return transaction(txn);
    }

    /** {approve, note, paymentReference (on approval)}: someone other than the requester decides and pays it. */
    @Transactional
    public Transaction decideWithdrawal(String txnRef, JsonNode body) {
        AppUser user = user("APPROVE_BENEFIT");
        Transaction t = transaction(txnRef);
        if (!PENDING.equals(t.status())) {
            throw new ConflictException(txnRef + " is already " + t.status().toLowerCase(Locale.ROOT) + ".");
        }
        if (user.getUsername().equalsIgnoreCase(t.requestedBy())) {
            throw new NoAuthorizationException("You requested " + txnRef + ", so someone else must decide it.");
        }
        String note = text(body, "note", 500);
        boolean approve = body.path("approve").asBoolean(false);
        Map<String, Object> a = jdbc.queryForMap("select * from sav_account where account_ref = (select account_ref from"
                + " sav_transaction where txn_ref = ?)", txnRef);
        String ref = (String) a.get("account_ref");
        if (!approve) {
            jdbc.update("update sav_transaction set status = 'REJECTED', decided_by = ?, decided_at = ?, decision_note = ?"
                    + " where txn_ref = ?", user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), note, txnRef);
            evidence.record(user.getUsername(), "Rejected savings withdrawal", "SavingsAccount", ref, txnRef + ": " + note);
            return transaction(txnRef);
        }
        String payment = text(body, "paymentReference", 60);
        BigDecimal balance = balanceAt(ref, null);
        if (balance.add(t.amount()).signum() < 0) {
            throw new IllegalArgumentException("The account no longer holds " + Money.display(t.amount().negate()) + ".");
        }
        jdbc.update("update sav_transaction set status = 'POSTED', balance_after = ?, decided_by = ?, decided_at = ?,"
                + " decision_note = ?, payment_reference = ? where txn_ref = ?", balance.add(t.amount()),
                user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), note, payment, txnRef);
        refreshTotals(ref);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("policyRef", a.get("policy_ref"));
        data.put("customerName", a.get("customer_name") == null ? "" : a.get("customer_name"));
        data.put("product", a.get("product"));
        data.put("benefitRef", txnRef);
        data.put("benefitType", "PARTIAL_WITHDRAWAL");
        data.put("amount", t.amount().negate().toPlainString());
        data.put("paymentReference", payment);
        outbox.publish(Events.BENEFIT_PAID, txnRef, data, user.getUsername());
        evidence.record(user.getUsername(), "Approved and paid savings withdrawal", "SavingsAccount", ref,
                txnRef + " " + Money.text(t.amount().negate()) + " paid (" + payment + "): " + note);
        return transaction(txnRef);
    }

    // ── values used by the contractual benefits ─────────────────────────────────────────────────

    /** Maturity: the sum assured or the savings account, whichever is more. */
    public Valuation maturityValue(InsurancePolicy policy) {
        Map<String, Object> a = accountRow(policy.getRef());
        BigDecimal balance = balanceAt((String) a.get("account_ref"), null);
        BigDecimal sumAssured = policy.getAmount() == null ? BigDecimal.ZERO : policy.getAmount();
        BigDecimal value = balance.max(sumAssured);
        return new Valuation(value, "Maturity value: the greater of the sum assured " + Money.text(sumAssured)
                + " and the savings account " + Money.text(balance) + " (" + a.get("account_ref") + ").");
    }

    /** Surrender: the savings account × the surrender rule's percent (the rest is the surrender charge). */
    public Valuation surrenderValue(InsurancePolicy policy, BigDecimal percent) {
        Map<String, Object> a = accountRow(policy.getRef());
        BigDecimal balance = balanceAt((String) a.get("account_ref"), null);
        BigDecimal value = balance.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        return new Valuation(value, percent.stripTrailingZeros().toPlainString() + "% of the savings account "
                + Money.text(balance) + " (" + a.get("account_ref") + "); surrender charge "
                + Money.text(balance.subtract(value)) + ".");
    }

    /** A maturity or surrender paid on a savings policy closes the account, its payout and charge on record. */
    @Transactional
    public void benefitPaid(String policyRef, String benefitType, BigDecimal amount, String benefitRef, String actor) {
        if (!"MATURITY".equals(benefitType) && !"SURRENDER".equals(benefitType)) {
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList("select * from sav_account where policy_ref = ? and status ="
                + " 'OPEN'", policyRef);
        if (rows.isEmpty()) {
            return;
        }
        String ref = (String) rows.get(0).get("account_ref");
        LocalDate today = com.nsure.common.BusinessTime.today();
        BigDecimal balance = balanceAt(ref, null);
        if ("SURRENDER".equals(benefitType)) {
            BigDecimal charge = balance.subtract(amount).max(BigDecimal.ZERO);
            if (charge.signum() > 0) {
                post(ref, policyRef, "SURRENDER_CHARGE", charge.negate(), today, benefitRef, null, "Surrender charge", actor);
            }
            post(ref, policyRef, "SURRENDER_PAYOUT", balance.subtract(charge).negate(), today, benefitRef, null,
                    "Surrender value paid (" + benefitRef + ")", actor);
        } else {
            post(ref, policyRef, "MATURITY_PAYOUT", balance.negate(), today, benefitRef, null, "Account paid at maturity"
                    + " within the maturity value " + Money.text(amount) + " (" + benefitRef + ")", actor);
        }
        jdbc.update("update sav_account set status = 'CLOSED', closed_on = ? where account_ref = ?", Date.valueOf(today), ref);
        refreshTotals(ref);
        evidence.record(actor, "Closed savings account", "SavingsAccount", ref, benefitType + " " + benefitRef + " paid "
                + Money.text(amount));
    }

    // ── declared rates ──────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Declaration> declarations() {
        user("READ_SERVICING");
        return jdbc.queryForList("select * from sav_declared_rate order by period_from desc, rate_type, id desc").stream()
                .map(SavingsAccounts::declaration).toList();
    }

    /** {product, rateType INTEREST|BONUS, periodFrom, periodTo, annualRatePercent, reason}: for another to approve. */
    @Transactional
    public Declaration propose(JsonNode body) {
        AppUser user = user("UPDATE_RATE_TABLE");
        String product = text(body, "product", 100);
        if (jdbc.queryForObject("select count(*) from sav_product_rule where product = ?", Integer.class, product) == 0) {
            throw new IllegalArgumentException(product + " has no savings account.");
        }
        String type = text(body, "rateType", 20).toUpperCase(Locale.ROOT);
        if (!List.of("INTEREST", "BONUS").contains(type)) {
            throw new com.nsure.common.exception.InvalidFieldException("rateType", "rateType must be INTEREST or BONUS.");
        }
        LocalDate from = parse(body, "periodFrom");
        LocalDate to = parse(body, "periodTo");
        if (to.isBefore(from)) {
            throw new IllegalArgumentException("The period ends before it starts.");
        }
        BigDecimal rate = money(body, "annualRatePercent");
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(25)) > 0) {
            throw new IllegalArgumentException("A declared rate is 0–25% a year.");
        }
        String reason = text(body, "reason", 500);
        if (jdbc.queryForObject("select count(*) from sav_declared_rate where product = ? and rate_type = ? and status in"
                + " ('APPROVED', 'PROPOSED') and period_from <= ? and period_to >= ?", Integer.class, product, type,
                Date.valueOf(to), Date.valueOf(from)) > 0) {
            throw new ConflictException("A " + type.toLowerCase(Locale.ROOT) + " rate is already declared or proposed for"
                    + " part of " + from + " to " + to + ".");
        }
        jdbc.update("insert into sav_declared_rate (product, rate_type, period_from, period_to, annual_rate_percent,"
                + " status, reason, proposed_by, proposed_at) values (?, ?, ?, ?, ?, 'PROPOSED', ?, ?, ?)", product, type,
                Date.valueOf(from), Date.valueOf(to), rate, reason, user.getUsername(), Timestamp.valueOf(LocalDateTime.now()));
        Long id = jdbc.queryForObject("select max(id) from sav_declared_rate where product = ? and rate_type = ?",
                Long.class, product, type);
        evidence.record(user.getUsername(), "Proposed declared savings rate", "SavingsDeclaration", String.valueOf(id),
                type + " " + rate.stripTrailingZeros().toPlainString() + "% " + from + " to " + to + ": " + reason);
        return declaration(id);
    }

    /** {approve, note}: an actuary other than the proposer approves or rejects the declared rate. */
    @Transactional
    public Declaration decideDeclaration(long id, JsonNode body) {
        AppUser user = user("PUBLISH_RATE_TABLE");
        Declaration d = declaration(id);
        if (!"PROPOSED".equals(d.status())) {
            throw new ConflictException("Declaration " + id + " is already " + d.status().toLowerCase(Locale.ROOT) + ".");
        }
        if (user.getUsername().equalsIgnoreCase(d.proposedBy())) {
            throw new NoAuthorizationException("You proposed this rate, so someone else must decide it.");
        }
        boolean approve = body.path("approve").asBoolean(false);
        String note = text(body, "note", 500);
        jdbc.update("update sav_declared_rate set status = ?, decided_by = ?, decided_at = ?, decision_note = ? where id = ?",
                approve ? "APPROVED" : "REJECTED", user.getUsername(), Timestamp.valueOf(LocalDateTime.now()), note, id);
        evidence.record(user.getUsername(), approve ? "Approved declared savings rate" : "Rejected declared savings rate",
                "SavingsDeclaration", String.valueOf(id), note);
        return declaration(id);
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    private Account account(String policyRef, boolean withTransactions) {
        Map<String, Object> a = accountRow(policyRef);
        String ref = (String) a.get("account_ref");
        InsurancePolicy policy = policy(policyRef);
        List<String> notes = new ArrayList<>();
        Object interestTo = a.get("interest_to");
        if (OPEN.equals(a.get("status")) && interestTo != null
                && date(interestTo).isBefore(YearMonth.from(com.nsure.common.BusinessTime.today()).minusMonths(1).atEndOfMonth())) {
            notes.add("Interest is credited to " + date(interestTo) + "; run the savings crediting to bring it up to date.");
        }
        return new Account(ref, policyRef, (String) a.get("product"), (String) a.get("customer_ref"),
                (String) a.get("customer_name"), (String) a.get("status"), date(a.get("opened_on")),
                a.get("closed_on") == null ? null : date(a.get("closed_on")), balanceAt(ref, null),
                dec(a.get("contributions")), dec(a.get("interest")), dec(a.get("bonuses")), dec(a.get("withdrawals")),
                interestTo == null ? null : date(interestTo), dec(a.get("allocation_percent")), policy.getAmount(),
                policy.getTermYears(), policy.getStatus(), withTransactions ? transactions(ref) : List.of(), notes);
    }

    private Map<String, Object> accountRow(String policyRef) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from sav_account where policy_ref = ?", policyRef);
        if (rows.isEmpty()) {
            throw new NotFoundException(policyRef + " has no savings account. Savings accounts open for in-force savings"
                    + " policies when the savings run is run.");
        }
        return rows.get(0);
    }

    private InsurancePolicy policy(String policyRef) {
        return em.createQuery("select p from InsurancePolicy p where p.ref = :ref", InsurancePolicy.class)
                .setParameter("ref", policyRef).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Policy " + policyRef + " not found"));
    }

    private List<Transaction> transactions(String accountRef) {
        return jdbc.queryForList("select * from sav_transaction where account_ref = ? order by effective_date, id",
                accountRef).stream().map(SavingsAccounts::transaction).toList();
    }

    private Transaction transaction(String txnRef) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from sav_transaction where txn_ref = ?", txnRef);
        if (rows.isEmpty()) {
            throw new NotFoundException("Savings transaction " + txnRef + " not found");
        }
        return transaction(rows.get(0));
    }

    private static Transaction transaction(Map<String, Object> r) {
        return new Transaction((String) r.get("txn_ref"), (String) r.get("txn_type"), dec(r.get("amount")),
                r.get("balance_after") == null ? null : dec(r.get("balance_after")), date(r.get("effective_date")),
                (String) r.get("source_ref"), r.get("rate_percent") == null ? null : dec(r.get("rate_percent")),
                (String) r.get("reason"), (String) r.get("status"), (String) r.get("requested_by"),
                time(r.get("requested_at")), (String) r.get("decided_by"), time(r.get("decided_at")),
                (String) r.get("decision_note"), (String) r.get("payment_reference"));
    }

    private Declaration declaration(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from sav_declared_rate where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Declared rate " + id + " not found");
        }
        return declaration(rows.get(0));
    }

    private static Declaration declaration(Map<String, Object> r) {
        return new Declaration(((Number) r.get("id")).longValue(), (String) r.get("product"), (String) r.get("rate_type"),
                date(r.get("period_from")), date(r.get("period_to")), dec(r.get("annual_rate_percent")),
                (String) r.get("status"), (String) r.get("reason"), (String) r.get("proposed_by"),
                time(r.get("proposed_at")), (String) r.get("decided_by"), time(r.get("decided_at")),
                (String) r.get("decision_note"));
    }

    private void post(String accountRef, String policyRef, String type, BigDecimal amount, LocalDate on, String source,
            BigDecimal rate, String reason, String actor) {
        String policy = policyRef != null ? policyRef : jdbc.queryForObject("select policy_ref from sav_account where"
                + " account_ref = ?", String.class, accountRef);
        BigDecimal after = balanceAt(accountRef, null).add(amount);
        jdbc.update("insert into sav_transaction (txn_ref, account_ref, policy_ref, txn_type, amount, balance_after,"
                + " effective_date, source_ref, rate_percent, reason, status, requested_by, requested_at) values (?, ?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, 'POSTED', ?, ?)", numbers.next("SVT-", 6, () -> 0L), accountRef, policy, type,
                amount, after, Date.valueOf(on), source, rate, reason == null ? null : clip(reason, 500), actor,
                Timestamp.valueOf(LocalDateTime.now()));
    }

    private boolean exists(String accountRef, String type, String source) {
        return jdbc.queryForObject("select count(*) from sav_transaction where account_ref = ? and txn_type = ? and"
                + " source_ref = ?", Integer.class, accountRef, type, source) > 0;
    }

    /** The posted balance, as at the end of {@code on} (or everything posted when null). */
    private BigDecimal balanceAt(String accountRef, LocalDate on) {
        BigDecimal sum = on == null
                ? jdbc.queryForObject("select coalesce(sum(amount), 0) from sav_transaction where account_ref = ? and"
                        + " status = 'POSTED'", BigDecimal.class, accountRef)
                : jdbc.queryForObject("select coalesce(sum(amount), 0) from sav_transaction where account_ref = ? and"
                        + " status = 'POSTED' and effective_date <= ?", BigDecimal.class, accountRef, Date.valueOf(on));
        return (sum == null ? BigDecimal.ZERO : sum).setScale(2, RoundingMode.HALF_UP);
    }

    private void refreshTotals(String accountRef) {
        Map<String, BigDecimal> by = new LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("select txn_type, coalesce(sum(amount), 0) total from"
                + " sav_transaction where account_ref = ? and status = 'POSTED' group by txn_type", accountRef)) {
            by.put((String) r.get("txn_type"), dec(r.get("total")));
        }
        BigDecimal contributions = by.getOrDefault("CONTRIBUTION", BigDecimal.ZERO)
                .add(by.getOrDefault("CONTRIBUTION_REVERSED", BigDecimal.ZERO));
        BigDecimal out = by.getOrDefault("WITHDRAWAL", BigDecimal.ZERO).add(by.getOrDefault("SURRENDER_PAYOUT", BigDecimal.ZERO))
                .add(by.getOrDefault("SURRENDER_CHARGE", BigDecimal.ZERO)).add(by.getOrDefault("MATURITY_PAYOUT", BigDecimal.ZERO))
                .negate();
        jdbc.update("update sav_account set balance = ?, contributions = ?, interest = ?, bonuses = ?, withdrawals = ? where"
                + " account_ref = ?", balanceAt(accountRef, null), contributions,
                by.getOrDefault("INTEREST", BigDecimal.ZERO), by.getOrDefault("BONUS", BigDecimal.ZERO), out, accountRef);
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static BigDecimal money(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required.");
        }
        try {
            return new BigDecimal(body.get(field).asText().trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " must be a number.");
        }
    }

    private static String text(JsonNode body, String field, int max) {
        String value = body == null || !body.hasNonNull(field) ? "" : body.get(field).asText().trim();
        if (value.isEmpty()) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " is required.");
        }
        return clip(value, max);
    }

    private static LocalDate parse(JsonNode body, String field) {
        try {
            return LocalDate.parse(text(body, field, 10));
        } catch (java.time.format.DateTimeParseException ex) {
            throw new com.nsure.common.exception.InvalidFieldException(field, field + " must be a date (yyyy-MM-dd).");
        }
    }

    private static LocalDate date(Object value) {
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toLocalDate();
        }
        return value == null ? null : LocalDate.parse(value.toString().substring(0, 10));
    }

    private static LocalDateTime time(Object value) {
        if (value instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().withNano(0);
        }
        if (value instanceof LocalDateTime t) {
            return t.withNano(0);
        }
        return null;
    }

    private static BigDecimal dec(Object value) {
        return value == null ? BigDecimal.ZERO : new BigDecimal(value.toString());
    }

    private static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
