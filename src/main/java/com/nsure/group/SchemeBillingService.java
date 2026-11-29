package com.nsure.group;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.portfolio.GroupScheme;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Scheme billing (GL05): one invoice per scheme and month with a line per member on cover, pro-rated by days covered
 * for mid-month joiners and leavers (AT-GL05-01), and sponsor receipts allocated against it where a short payment
 * leaves an explicit outstanding balance (AT-GL05-02).
 */
@Service
public class SchemeBillingService {

    private static final Pattern PERIOD = Pattern.compile("\\d{4}-\\d{2}");

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final GroupRecords records;
    private final Outbox outbox;
    private final CoverHistory cover;
    private final SponsorAccountService account;
    private final BenefitBreakdown breakdown;
    private final com.nsure.audit.evidence.EvidenceChain audit;
    private final SupplementaryBilling supplementary;
    private final BenefitRules rules;
    private final int memberGraceDays;
    private final int memberCancellationDays;

    public SchemeBillingService(EntityManager em, PlatformSecurityContext security, GroupRecords records,
            Outbox outbox, CoverHistory cover, SponsorAccountService account, BenefitBreakdown breakdown,
            com.nsure.audit.evidence.EvidenceChain audit, SupplementaryBilling supplementary, BenefitRules rules,
            @org.springframework.beans.factory.annotation.Value("${nsure.group.billing.member-grace-days:30}")
            int memberGraceDays,
            @org.springframework.beans.factory.annotation.Value("${nsure.group.billing.member-cancellation-days:60}")
            int memberCancellationDays) {
        this.breakdown = breakdown;
        this.audit = audit;
        this.supplementary = supplementary;
        this.rules = rules;
        this.memberGraceDays = memberGraceDays;
        this.memberCancellationDays = memberCancellationDays;
        this.em = em;
        this.security = security;
        this.records = records;
        this.outbox = outbox;
        this.cover = cover;
        this.account = account;
    }

    /** Issues the invoice for a month, or returns the one already issued for that scheme and month. */
    @Transactional
    public GroupViews.InvoiceView invoice(String schemeRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        String periodText = GroupRecords.requiredText(body, "period", "Period", 7);
        YearMonth period;
        try {
            if (!PERIOD.matcher(periodText).matches()) {
                throw new DateTimeParseException("bad period", periodText, 0);
            }
            period = YearMonth.parse(periodText);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Period must be a month in the format yyyy-MM");
        }
        GroupScheme scheme = records.lockedScheme(schemeRef);
        com.nsure.common.ExpectedVersion.check("Scheme " + schemeRef, scheme.getRowVersion());
        SchemeInvoice existing = em.createQuery("select i from SchemeInvoice i where i.scheme = :scheme"
                        + " and i.period = :period", SchemeInvoice.class)
                .setParameter("scheme", scheme)
                .setParameter("period", period.toString())
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (existing != null) {
            return records.invoiceView(existing);
        }

        // NS-GL05-001: a quarterly, half-yearly or annual scheme is billed for that many calendar months at once.
        int months = CoverHistory.months(scheme.getBillingFrequency());
        LocalDate start = period.atDay(1);
        LocalDate end = period.plusMonths(months - 1L).atEndOfMonth();
        Long overlap = em.createQuery("select count(i) from SchemeInvoice i where i.scheme = :scheme"
                        + " and i.periodStart <= :end and i.periodEnd >= :start", Long.class)
                .setParameter("scheme", scheme).setParameter("start", start).setParameter("end", end)
                .getSingleResult();
        if (overlap != null && overlap > 0) {
            throw new com.nsure.common.exception.ConflictException("Scheme " + schemeRef
                    + " already has an invoice covering " + start + " to " + end + ".");
        }
        int daysInPeriod = (int) ChronoUnit.DAYS.between(start, end) + 1;
        List<SchemeMember> members = em.createQuery("select m from SchemeMember m join fetch m.category"
                        + " where m.scheme = :scheme and m.joinDate <= :end"
                        + " and (m.exitDate is null or m.exitDate >= :start)"
                        + " and m.status <> :declined order by m.memberKey, m.id", SchemeMember.class)
                .setParameter("scheme", scheme)
                .setParameter("start", start)
                .setParameter("end", end)
                .setParameter("declined", SchemeMember.DECLINED)
                .getResultList();

        SchemeInvoice invoice = new SchemeInvoice(records.nextRef(SchemeInvoice.class, "GIN-", 5), scheme,
                period.toString(), start, end, user.getUsername());
        // Scheme years run from the inception anniversary (renewal moves the renewal date on by a year).
        invoice.policyYear(Math.max(1, java.time.Period.between(scheme.getInceptionDate(), start).getYears() + 1));
        List<InvoiceLine> lines = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO.setScale(2);
        // Each day is priced on the cover period and category rate version in force that day (NS-GL04-004,
        // NS-GL05-005): a mid-month salary change or a renewal inside the month bills both sides of it. Pending cover
        // is never billed, only the accepted (authorised) amount (AT-GL03-01); suspended days are not billed.
        Map<Long, List<MemberCoverPeriod>> periods = cover.periods(members);
        List<BenefitCategory> categories = records.categories(scheme);
        cover.ensureVersions(scheme, categories, user.getUsername());
        Map<Long, List<CategoryVersion>> versions = cover.versions(categories);
        BenefitBreakdown.Scheme benefits = breakdown.forScheme(scheme);
        List<InvoiceLineBenefit> shares = new ArrayList<>();
        for (SchemeMember member : members) {
            CoverHistory.Priced priced = cover.price(member, periods.get(member.getId()), versions, start, end);
            if (priced.daysCovered() <= 0 || priced.premium().signum() <= 0 && priced.cover().signum() <= 0) {
                continue;
            }
            InvoiceLine line = new InvoiceLine(invoice, member, priced.categoryCode(), priced.cover(), priced.rate(),
                    priced.daysCovered(), daysInPeriod, priced.premium());
            // The benefit-level breakdown of the member's premium, on the benefits the category has at period end.
            LocalDate asAt = member.getExitDate() != null && member.getExitDate().isBefore(end) ? member.getExitDate() : end;
            List<BenefitBreakdown.Share> split = benefits.split(member, priced.categoryCode(), priced.cover(),
                    priced.premium(), asAt);
            line.benefits(BenefitBreakdown.code(split));
            for (BenefitBreakdown.Share sh : split) {
                shares.add(new InvoiceLineBenefit(line, sh.benefitType(), sh.sumAssured(), sh.sharePercent(),
                        sh.premium(), sh.basis()));
            }
            lines.add(line);
            total = total.add(priced.premium());
        }
        invoice.pricedOn(cover.prorationBasis(), (months == 1 ? "Category rate versions in force on each day of "
                + period : months + " months (" + scheme.getBillingFrequency()
                + ") from " + start + " to " + end + "; category rate versions in force on each day"));
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("No member of scheme " + schemeRef + " was on cover in " + period
                    + "; there is nothing to invoice");
        }
        invoice.totals(total, lines.size());
        em.persist(invoice);
        lines.forEach(em::persist);
        shares.forEach(em::persist);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemeRef", scheme.getRef());
        data.put("schemeName", scheme.getName());
        data.put("product", "Group Life");
        data.put("invoiceRef", invoice.getRef());
        data.put("period", invoice.getPeriod());
        data.put("policyYear", invoice.getPolicyYear());
        data.put("amount", total.toPlainString());
        outbox.publish(Events.SCHEME_INVOICE_ISSUED, invoice.getRef(), data, user.getUsername());
        return records.invoiceView(invoice);
    }

    /**
     * The arrears queue (GL05 workspace): every scheme invoice still owed after its billing period ended, oldest
     * first, with the days overdue and any amount the sponsor disputes.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> arrears() {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<SchemeInvoice> owed = em.createQuery("select i from SchemeInvoice i join fetch i.scheme"
                        + " where i.outstanding > 0 and i.periodEnd < :today order by i.periodEnd, i.id", SchemeInvoice.class)
                .setParameter("today", today).getResultList();
        Map<String, GroupViews.InvoiceView> views = new java.util.HashMap<>();
        records.invoiceViews(owed).forEach(v -> views.put(v.ref(), v));
        Map<Long, List<String>> blockers = new java.util.HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (SchemeInvoice i : owed) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("invoiceRef", i.getRef());
            v.put("schemeRef", i.getScheme().getRef());
            v.put("schemeName", i.getScheme().getName());
            v.put("schemeStatus", i.getScheme().getStatus());
            v.put("period", i.getPeriod());
            v.put("policyYear", i.getPolicyYear());
            v.put("amount", i.getAmount());
            v.put("outstanding", i.getOutstanding());
            v.put("disputedAmount", views.get(i.getRef()).disputedAmount());
            v.put("status", i.getStatus());
            v.put("daysOverdue", ChronoUnit.DAYS.between(i.getPeriodEnd(), today));
            // NS-GL05-004: grace period, stage and what must be resolved before any adverse cover action.
            v.putAll(account.arrearsStage(i, today));
            v.put("blockers", blockers.computeIfAbsent(i.getScheme().getId(),
                    k -> account.escalationBlockers(i.getScheme())));
            v.put("pendingLapse", em.createQuery("select l.ref from SchemeLapse l where l.scheme = :s"
                    + " and l.status = 'PROPOSED'", String.class).setParameter("s", i.getScheme()).setMaxResults(1)
                    .getResultStream().findFirst().orElse(null));
            out.add(v);
        }
        return out;
    }

    /**
     * {memberKey, action RAISE|RESOLVE, note}: the sponsor disputes (or settles a dispute about) one member's line.
     * The dispute is tracked on the line and the invoice's disputed amount; it never changes the member's cover or the
     * receivable by itself (NS-GL05-003).
     */
    @Transactional
    public GroupViews.InvoiceView dispute(String invoiceRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeInvoice invoice = em.createQuery("select i from SchemeInvoice i join fetch i.scheme where i.ref = :ref",
                        SchemeInvoice.class)
                .setParameter("ref", invoiceRef)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Invoice " + invoiceRef + " not found"));
        String key = GroupRecords.requiredText(body, "memberKey", "Member key", 40);
        String action = GroupRecords.requiredText(body, "action", "Action", 10).toUpperCase(java.util.Locale.ROOT);
        String note = GroupRecords.requiredText(body, "note", "Note", 300);
        InvoiceLine line = em.createQuery("select l from InvoiceLine l where l.invoice = :i and l.memberKey = :k",
                        InvoiceLine.class)
                .setParameter("i", invoice).setParameter("k", key).getResultStream().findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Invoice " + invoiceRef + " has no line for " + key));
        if ("RAISE".equals(action)) {
            if ("OPEN".equals(line.getDisputeStatus())) {
                throw new com.nsure.common.exception.ConflictException(key + " is already disputed on " + invoiceRef);
            }
            line.dispute("OPEN", note, user.getUsername());
        } else if ("RESOLVE".equals(action)) {
            if (!"OPEN".equals(line.getDisputeStatus())) {
                throw new IllegalArgumentException(key + " has no open dispute on " + invoiceRef);
            }
            line.dispute("RESOLVED", note, user.getUsername());
        } else {
            throw new IllegalArgumentException("Action must be RAISE or RESOLVE");
        }
        account.disputeChanged(invoice, line, user.getUsername());
        em.flush();
        return records.invoiceView(invoice);
    }

    /**
     * Allocates a sponsor payment to an invoice. A repeated payer reference returns the existing allocation; an
     * overpayment is refused; a short payment leaves the invoice Partially Paid with the balance outstanding.
     */
    @Transactional
    public GroupViews.ReceiptAllocationView receipt(String invoiceRef, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeInvoice invoice = em.createQuery("select i from SchemeInvoice i join fetch i.scheme where i.ref = :ref",
                        SchemeInvoice.class)
                .setParameter("ref", invoiceRef)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream()
                .findFirst()
                .orElseThrow(() -> new NotFoundException("Invoice " + invoiceRef + " not found"));
        String reference = GroupRecords.requiredText(body, "reference", "Payment reference", 80);
        SponsorReceipt existing = em.createQuery("select r from SponsorReceipt r where r.invoice = :invoice"
                        + " and r.reference = :reference", SponsorReceipt.class)
                .setParameter("invoice", invoice)
                .setParameter("reference", reference)
                .getResultStream()
                .findFirst()
                .orElse(null);
        if (existing != null) {
            return new GroupViews.ReceiptAllocationView(GroupRecords.receiptView(existing), records.invoiceView(invoice));
        }
        BigDecimal amount = GroupRecords.money(GroupRecords.decimal(body, "amount", "Amount"), "Amount", false);
        if (SchemeInvoice.PAID.equals(invoice.getStatus())) {
            throw new IllegalArgumentException("Invoice " + invoiceRef + " is already paid");
        }
        if (amount.compareTo(invoice.getOutstanding()) > 0) {
            throw new IllegalArgumentException("The receipt of " + amount.toPlainString()
                    + " is more than the outstanding balance of " + invoice.getOutstanding().toPlainString());
        }
        invoice.allocate(amount);
        SponsorReceipt receipt = new SponsorReceipt(records.nextRef(SponsorReceipt.class, "GRC-", 5), invoice,
                reference, amount, user.getUsername());
        em.persist(receipt);
        account.afterAllocation(invoice, user.getUsername());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemeRef", invoice.getScheme().getRef());
        data.put("invoiceRef", invoice.getRef());
        data.put("receiptRef", receipt.getRef());
        data.put("amount", amount.toPlainString());
        data.put("outstanding", invoice.getOutstanding().toPlainString());
        outbox.publish(Events.SPONSOR_RECEIPT_ALLOCATED, receipt.getRef(), data, user.getUsername());
        em.flush();
        return new GroupViews.ReceiptAllocationView(GroupRecords.receiptView(receipt), records.invoiceView(invoice));
    }

    // ── billing frequency (NS-GL05-001) ───────────────────────────────────────────────────────────

    /**
     * {billingFrequency, reason}: changes how often the scheme is billed, from its next invoice on. Invoices already
     * issued keep the months they bill; the next one must start after the last one ends.
     */
    @Transactional
    public GroupViews.SchemeDetailView billingFrequency(String schemeRef, JsonNode body, GroupSchemeService schemes) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_SCHEME");
        GroupScheme scheme = records.lockedScheme(schemeRef);
        if ("CLOSED".equals(scheme.getStatus())) {
            throw new IllegalArgumentException(schemeRef + " is closed; its billing cannot change.");
        }
        String frequency = GroupRecords.requiredText(body, "billingFrequency", "Billing frequency", 20)
                .toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("MONTHLY", "QUARTERLY", "SEMI_ANNUAL", "ANNUAL").contains(frequency)) {
            throw new IllegalArgumentException("Billing frequency must be MONTHLY, QUARTERLY, SEMI_ANNUAL or ANNUAL.");
        }
        String reason = GroupRecords.requiredText(body, "reason", "Reason", 300);
        String before = scheme.getBillingFrequency();
        if (!frequency.equals(before)) {
            scheme.setBillingFrequency(frequency);
            audit.record(user.getUsername(), "Billing frequency changed", "Scheme", schemeRef, before + " to "
                    + frequency + " from the next invoice: " + reason);
        }
        em.flush();
        return schemes.scheme(schemeRef);
    }

    // ── member arrears (NS-GL05-004) ──────────────────────────────────────────────────────────────

    /**
     * NS-GL05-004: members whose invoice line is still unpaid after the period ended, with the member-level rules:
     * grace ({@code nsure.group.billing.member-grace-days}) after the line's due date before the member may be
     * suspended, and cancellation ({@code nsure.group.billing.member-cancellation-days}) after it before a suspended
     * member's cover may be cancelled; and what must be resolved before either (the member's own disputed line,
     * unallocated sponsor money, a disability benefit in payment where cover continues during disability). Scheme
     * arrears stay as they are; this is the member's own share.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> memberArrears() {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<Map<String, Object>> out = new ArrayList<>();
        Map<Long, List<String>> blockers = new java.util.HashMap<>();
        for (InvoiceLine line : em.createQuery("select l from InvoiceLine l join fetch l.invoice i join fetch i.scheme"
                        + " where i.periodEnd < :today and l.paidAmount < l.premium order by i.periodEnd, l.memberKey",
                        InvoiceLine.class).setParameter("today", today).getResultList()) {
            SchemeMember member = em.find(SchemeMember.class, line.getMemberId());
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("memberId", line.getMemberId());
            v.put("memberKey", line.getMemberKey());
            v.put("memberName", line.getMemberName());
            v.put("memberStatus", member == null ? null : member.getStatus());
            v.put("invoiceRef", line.getInvoice().getRef());
            v.put("schemeRef", line.getInvoice().getScheme().getRef());
            v.put("owed", line.getPremium().subtract(line.getPaidAmount()));
            v.put("periodEnd", line.getInvoice().getPeriodEnd());
            v.putAll(memberStage(line, today));
            v.put("disputed", "OPEN".equals(line.getDisputeStatus()));
            v.put("blockers", member == null ? List.of() : blockers.computeIfAbsent(member.getId(),
                    k -> memberBlockers(member)));
            out.add(v);
        }
        return out;
    }

    /** NS-GL05-004: a member's arrears steps, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> memberArrearsHistory(Long memberId) {
        security.authenticatedUser().validateHasPermissionTo("READ_SCHEME");
        return em.createQuery("select a from MemberArrearsAction a where a.memberId = :m order by a.id desc",
                MemberArrearsAction.class).setParameter("m", memberId).getResultList().stream().map(a -> {
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("action", a.getAction());
                    v.put("outcome", a.getOutcome());
                    v.put("invoiceRef", a.getInvoiceRef());
                    v.put("effectiveDate", a.getEffectiveDate());
                    v.put("reason", a.getReason());
                    v.put("blockers", a.getBlockers());
                    v.put("actedBy", a.getActedBy());
                    v.put("actedAt", a.getActedAt());
                    return v;
                }).toList();
    }

    /** The member-level rule dates of an unpaid line: due, grace end, cancellable from, and the stage today. */
    private Map<String, Object> memberStage(InvoiceLine line, LocalDate today) {
        LocalDate due = line.getInvoice().getPeriodEnd();
        LocalDate graceEnds = due.plusDays(memberGraceDays);
        LocalDate cancellableFrom = due.plusDays(memberCancellationDays);
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("dueDate", due);
        v.put("graceEnds", graceEnds);
        v.put("cancellableFrom", cancellableFrom);
        v.put("stage", !today.isAfter(due) ? "DUE" : !today.isAfter(graceEnds) ? "IN_GRACE"
                : today.isBefore(cancellableFrom) ? "SUSPENDABLE" : "CANCELLABLE");
        return v;
    }

    /**
     * What must be resolved before adverse action on one member: the member's own disputed lines on unpaid invoices,
     * sponsor money or credit not yet allocated (it may be this member's premium), and a disability or income benefit
     * in payment where the scheme's GLA terms continue cover during disability (PACK-GLA).
     */
    List<String> memberBlockers(SchemeMember member) {
        List<String> out = new ArrayList<>();
        Long disputes = em.createQuery("select count(l) from InvoiceLine l where l.memberId = :m"
                + " and l.disputeStatus = 'OPEN' and l.paidAmount < l.premium", Long.class)
                .setParameter("m", member.getId()).getSingleResult();
        if (disputes > 0) {
            out.add(member.getMemberKey() + "'s premium is disputed on " + disputes + " unpaid line(s)");
        }
        BigDecimal held = em.createQuery("select coalesce(sum(p.unallocated), 0) from SponsorPayment p"
                + " where p.scheme = :s and p.unallocated > 0", BigDecimal.class).setParameter("s", member.getScheme())
                .getSingleResult();
        if (held.signum() > 0) {
            out.add(held.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString()
                    + " of sponsor money or credit is unallocated and may cover this member");
        }
        String continuity = continuityClaim(member);
        if (continuity != null) {
            out.add("A disability benefit is in payment (" + continuity + ") and the scheme's life cover continues"
                    + " during disability");
        }
        return out;
    }

    /** An income or disability claim of the member in payment while CONTINUE_DURING_DISABILITY is YES, or null. */
    private String continuityClaim(SchemeMember member) {
        for (GroupClaim c : em.createQuery("select c from GroupClaim c where c.member.memberKey = :k and c.scheme = :s"
                        + " and c.status = :paying and c.benefitType in :types", GroupClaim.class)
                .setParameter("k", member.getMemberKey()).setParameter("s", member.getScheme())
                .setParameter("paying", GroupClaim.IN_PAYMENT)
                .setParameter("types", List.of("INCOME_PROTECTION", "LUMP_SUM_DISABILITY")).getResultList()) {
            if ("YES".equals(rules.resolved(member.getScheme().getRef(), member.getCategory().getCode(), "GLA",
                    com.nsure.common.BusinessTime.today()).get("CONTINUE_DURING_DISABILITY"))) {
                return c.getRef();
            }
        }
        return null;
    }

    /** The member's oldest line still unpaid after its period ended, or null. */
    private InvoiceLine oldestUnpaid(Long memberId, LocalDate today) {
        return em.createQuery("select l from InvoiceLine l join fetch l.invoice i where l.memberId = :id"
                        + " and i.periodEnd < :today and l.paidAmount < l.premium order by i.periodEnd, l.id",
                        InvoiceLine.class)
                .setParameter("id", memberId).setParameter("today", today).setMaxResults(1).getResultStream()
                .findFirst().orElse(null);
    }

    private SchemeMember lockedMember(Long memberId) {
        SchemeMember member = em.find(SchemeMember.class, memberId, LockModeType.PESSIMISTIC_WRITE);
        if (member == null) {
            throw new NotFoundException("Member " + memberId + " not found");
        }
        return member;
    }

    /**
     * {reason}: suspends a member whose own line is unpaid beyond the member grace period. Disputed lines, unallocated
     * sponsor money or a disability benefit in payment (with continuity) escalate instead, recorded, and nothing
     * changes. Someone can reactivate the member from the member record.
     */
    @Transactional
    public Map<String, Object> suspendForArrears(Long memberId, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeMember member = lockedMember(memberId);
        LocalDate today = com.nsure.common.BusinessTime.today();
        String reason = GroupRecords.requiredText(body, "reason", "Reason", 500);
        InvoiceLine line = oldestUnpaid(memberId, today);
        if (line == null) {
            throw new IllegalArgumentException(member.fullName() + " has no unpaid premium after the billing period.");
        }
        if (SchemeMember.SUSPENDED.equals(member.getStatus())) {
            throw new com.nsure.common.exception.ConflictException(member.fullName() + " is already suspended.");
        }
        if (!SchemeMember.ON_COVER.contains(member.getStatus())) {
            throw new IllegalArgumentException(member.fullName() + " is " + member.getStatus().toLowerCase(java.util.Locale.ROOT)
                    + "; only a member on cover can be suspended.");
        }
        Map<String, Object> stage = memberStage(line, today);
        if (!today.isAfter((LocalDate) stage.get("graceEnds"))) {
            throw new IllegalArgumentException(member.fullName() + "'s line on " + line.getInvoice().getRef()
                    + " is in its " + memberGraceDays + "-day grace period until " + stage.get("graceEnds")
                    + "; the member cannot be suspended before then.");
        }
        return adverse(member, line, MemberArrearsAction.SUSPEND, reason, today, user);
    }

    /**
     * {reason}: cancels the cover of a member suspended for arrears once the cancellation period after the unpaid line
     * has run, by someone other than the person who suspended them. Cover ends the day before the unpaid period, so
     * the member keeps cover to the paid-to date; invoiced months after it are credited (NS-GL05-002).
     */
    @Transactional
    public Map<String, Object> cancelForArrears(Long memberId, JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("BILL_SCHEME");
        SchemeMember member = lockedMember(memberId);
        LocalDate today = com.nsure.common.BusinessTime.today();
        String reason = GroupRecords.requiredText(body, "reason", "Reason", 500);
        InvoiceLine line = oldestUnpaid(memberId, today);
        if (line == null) {
            throw new IllegalArgumentException(member.fullName() + " has no unpaid premium after the billing period.");
        }
        MemberArrearsAction suspended = em.createQuery("select a from MemberArrearsAction a where a.memberId = :m"
                        + " and a.action = :s and a.outcome = :done order by a.id desc", MemberArrearsAction.class)
                .setParameter("m", memberId).setParameter("s", MemberArrearsAction.SUSPEND)
                .setParameter("done", MemberArrearsAction.DONE).setMaxResults(1).getResultStream().findFirst().orElse(null);
        if (!SchemeMember.SUSPENDED.equals(member.getStatus()) || suspended == null) {
            throw new IllegalArgumentException(member.fullName() + " must be suspended for arrears before the cover"
                    + " can be cancelled.");
        }
        if (user.getUsername().equalsIgnoreCase(suspended.getActedBy())) {
            throw new com.nsure.security.exception.NoAuthorizationException("You suspended " + member.fullName()
                    + ", so someone else decides the cancellation.");
        }
        Map<String, Object> stage = memberStage(line, today);
        if (today.isBefore((LocalDate) stage.get("cancellableFrom"))) {
            throw new IllegalArgumentException(member.fullName() + "'s cover can be cancelled for arrears from "
                    + stage.get("cancellableFrom") + " (" + memberCancellationDays + " days after the line was due).");
        }
        return adverse(member, line, MemberArrearsAction.CANCEL, reason, today, user);
    }

    private Map<String, Object> adverse(SchemeMember member, InvoiceLine line, String action, String reason,
            LocalDate today, AppUser user) {
        List<String> blockers = memberBlockers(member);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("memberId", member.getId());
        out.put("memberKey", member.getMemberKey());
        out.put("invoiceRef", line.getInvoice().getRef());
        if (!blockers.isEmpty()) {
            em.persist(new MemberArrearsAction(member, line.getInvoice().getRef(), action, MemberArrearsAction.ESCALATED,
                    null, reason, String.join("; ", blockers), user.getUsername()));
            audit.record(user.getUsername(), "Member arrears escalated", "SchemeMember", member.getMemberKey(),
                    action + " on " + line.getInvoice().getRef() + " held: " + String.join("; ", blockers));
            out.put("outcome", MemberArrearsAction.ESCALATED);
            out.put("blockers", blockers);
            out.put("status", member.getStatus());
            out.put("detail", "Nothing was changed. Resolve these first: " + String.join("; ", blockers) + ".");
            return out;
        }
        LocalDate effective;
        if (MemberArrearsAction.SUSPEND.equals(action)) {
            effective = today;
            member.suspend(today);
            records.memberChanged(new MemberChange(member, "SUSPENSION", today, member.getSalary(),
                    member.getAcceptedCover(), line.getInvoice().getRef(), "Suspended for unpaid member premium: "
                    + reason, user.getUsername()));
        } else {
            // Cover is kept to the paid-to date: it ends the day before the first unpaid period.
            LocalDate lastDay = line.getInvoice().getPeriodStart().minusDays(1);
            effective = lastDay.isBefore(member.getJoinDate()) ? member.getJoinDate() : lastDay;
            BigDecimal coverBefore = member.getAcceptedCover();
            cover.baseline(member);
            member.cease(effective);
            MemberChange change = new MemberChange(member, "CEASE", effective, member.getSalary(), coverBefore,
                    line.getInvoice().getRef(), "Cover cancelled for unpaid member premium: " + reason,
                    user.getUsername());
            records.memberChanged(change);
            cover.record(member, effective, "CEASE", change.getId());
            supplementary.reconcile(member.getScheme(), Map.of(member.getId(), effective), line.getInvoice().getRef(),
                    user.getUsername());
            records.refreshTotals(member.getScheme());
        }
        em.persist(new MemberArrearsAction(member, line.getInvoice().getRef(), action, MemberArrearsAction.DONE,
                effective, reason, null, user.getUsername()));
        audit.record(user.getUsername(), MemberArrearsAction.SUSPEND.equals(action) ? "Member suspended for arrears"
                : "Member cover cancelled for arrears", "SchemeMember", member.getMemberKey(), line.getInvoice().getRef()
                + " from " + effective + ": " + reason);
        em.flush();
        out.put("outcome", MemberArrearsAction.DONE);
        out.put("status", member.getStatus());
        out.put("effectiveDate", effective);
        out.put("reason", reason);
        out.put("actedBy", user.getUsername());
        return out;
    }
}
