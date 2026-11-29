package com.nsure.grouplife;

import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.common.exception.NotFoundException;
import com.nsure.grouplife.GroupLifeRecords.CreditLoan;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * WS-LENDER: the lender workspace's borrower certificates and cover schedule. A lender login sees only its own
 * borrowers: group credit loans on schemes whose lender agreement names that lender, and individual credit-life loans
 * it registered. The caller passes the one lender the partner login is tied to; a certificate of another lender's
 * borrower is the same answer as no certificate (404). Borrower identity numbers are masked. Each download is recorded
 * in the audit evidence.
 */
@Service
public class LenderDocuments {

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public LenderDocuments(EntityManager em, PlatformSecurityContext security, EvidenceChain audit) {
        this.em = em;
        this.security = security;
        this.audit = audit;
    }

    private AppUser user() {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("USE_PARTNER_PORTAL");
        return user;
    }

    /** The lender's borrower certificates: group credit loans and individual credit-life loans, newest first. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> certificates(String lenderRef) {
        user();
        List<Map<String, Object>> out = new ArrayList<>();
        for (CreditLoan l : groupLoans(lenderRef)) {
            out.add(groupView(l));
        }
        for (Object[] r : individualLoans(lenderRef, null)) {
            out.add(individualView(r));
        }
        return out;
    }

    /** One borrower's certificate as a PDF; another lender's borrower is not found. */
    @Transactional
    public byte[] certificate(String lenderRef, String certificateNo) {
        AppUser user = user();
        String lender = lenderName(lenderRef);
        CreditLoan g = groupLoans(lenderRef).stream().filter(l -> l.certificateNo.equals(certificateNo)).findFirst()
                .orElse(null);
        SchemePdf pdf;
        if (g != null) {
            Map<String, Object> v = groupView(g);
            pdf = new SchemePdf("Certificate " + certificateNo, "Borrower cover certificate", lender + " - group credit"
                    + " scheme " + g.schemeRef, "Issued to lender " + lenderRef + " on " + com.nsure.common.BusinessTime.today()
                    + " - group credit certificate " + certificateNo);
            details(pdf, v);
        } else {
            List<Object[]> rows = individualLoans(lenderRef, certificateNo);
            if (rows.isEmpty()) {
                throw new NotFoundException("Certificate " + certificateNo + " not found");
            }
            Map<String, Object> v = individualView(rows.get(0));
            pdf = new SchemePdf("Certificate " + certificateNo, "Borrower cover certificate", lender
                    + " - individual credit life", "Issued to lender " + lenderRef + " on "
                    + com.nsure.common.BusinessTime.today() + " - credit life policy " + certificateNo);
            details(pdf, v);
        }
        pdf.section("Notes").paragraph("Cover is limited to the benefits and caps of the lender agreement in force"
                + " and ends when the loan is settled, written off or reaches its term. This certificate shows the cover"
                + " on record today; it is not a claim decision.");
        audit.record(user.getUsername(), "Lender certificate downloaded", "Lender", lenderRef, certificateNo);
        return pdf.bytes();
    }

    /** The lender's cover schedule: every borrower on cover today, with cover amount and term, as a PDF. */
    @Transactional
    public byte[] coverSchedule(String lenderRef) {
        AppUser user = user();
        String lender = lenderName(lenderRef);
        List<Map<String, Object>> all = certificates(lenderRef);
        SchemePdf pdf = new SchemePdf("Cover schedule " + lenderRef, "Borrower cover schedule", lender + " ("
                + lenderRef + ") as at " + com.nsure.common.BusinessTime.today(), "Cover schedule for lender "
                + lenderRef + " - " + all.size() + " certificate(s)");
        BigDecimal total = BigDecimal.ZERO;
        pdf.section("Summary").row("Certificates", String.valueOf(all.size()));
        for (Map<String, Object> c : all) {
            if ("ACTIVE".equals(c.get("status")) && c.get("coverAmount") instanceof BigDecimal b) {
                total = total.add(b);
            }
        }
        pdf.row("Cover in force", Money.display(total));
        pdf.section("Borrowers");
        for (Map<String, Object> c : all) {
            pdf.row(String.valueOf(c.get("certificateNo")), c.get("borrowerName") + " - loan " + c.get("lenderLoanId")
                    + " - cover " + (c.get("coverAmount") == null ? "-" : Money.display((BigDecimal) c.get("coverAmount")))
                    + " - " + c.get("status") + (c.get("coverEndDate") == null ? "" : " to " + c.get("coverEndDate")));
        }
        audit.record(user.getUsername(), "Lender cover schedule downloaded", "Lender", lenderRef, all.size()
                + " certificate(s)");
        return pdf.bytes();
    }

    private static void details(SchemePdf pdf, Map<String, Object> v) {
        pdf.section("Borrower and loan")
                .row("Certificate", String.valueOf(v.get("certificateNo")))
                .row("Borrower", String.valueOf(v.get("borrowerName")))
                .row("Identity number", v.get("borrowerIdNumber") == null ? null : String.valueOf(v.get("borrowerIdNumber")))
                .row("Lender loan id", String.valueOf(v.get("lenderLoanId")))
                .row("Loan amount", v.get("loanAmount") == null ? null : Money.display((BigDecimal) v.get("loanAmount")))
                .row("Term", v.get("termMonths") + " months");
        pdf.section("Cover")
                .row("Status", String.valueOf(v.get("status")))
                .row("Cover amount", v.get("coverAmount") == null ? null : Money.display((BigDecimal) v.get("coverAmount")))
                .row("Outstanding balance", v.get("balance") == null ? null : Money.display((BigDecimal) v.get("balance")))
                .row("Benefits", v.get("benefits") == null ? null : String.valueOf(v.get("benefits")))
                .row("Cover from", v.get("startDate") == null ? null : String.valueOf(v.get("startDate")))
                .row("Cover to", v.get("coverEndDate") == null ? null : String.valueOf(v.get("coverEndDate")));
    }

    private String lenderName(String lenderRef) {
        Object name = em.createNativeQuery("select name from crd_lender where record_ref = ?1").setParameter(1, lenderRef)
                .getResultStream().findFirst().orElse(null);
        return name == null ? lenderRef : name.toString();
    }

    /** Group credit loans on schemes whose lender agreement names this lender. */
    private List<CreditLoan> groupLoans(String lenderRef) {
        return em.createQuery("select l from GroupCreditLoan l where l.schemeRef in (select a.schemeRef from"
                + " GroupLenderAgreement a where a.lenderRef = :lender) order by l.id desc", CreditLoan.class)
                .setParameter("lender", lenderRef).getResultList();
    }

    private static String mask(String id) {
        return id == null ? null : "*****" + id.substring(Math.max(0, id.length() - 4));
    }

    private static Map<String, Object> groupView(CreditLoan l) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("kind", "GROUP_CREDIT");
        v.put("certificateNo", l.certificateNo);
        v.put("schemeRef", l.schemeRef);
        v.put("lenderLoanId", l.lenderLoanId);
        v.put("borrowerName", l.borrowerName);
        v.put("borrowerIdNumber", mask(l.borrowerIdNumber));
        v.put("loanAmount", l.loanAmount);
        v.put("coverAmount", l.coverAmount);
        v.put("balance", l.balance);
        v.put("termMonths", l.termMonths);
        v.put("benefits", l.benefits == null ? "DEATH,DISABILITY" : l.benefits);
        v.put("startDate", l.startDate);
        v.put("coverEndDate", l.coverEndDate);
        v.put("status", l.status);
        return v;
    }

    /** Individual credit-life loans of the lender that have a policy: [ref, loanId, borrower, principal, balance,
     * term, status, policyRef, coverStart, policyAmount, policyStatus]. */
    @SuppressWarnings("unchecked")
    private List<Object[]> individualLoans(String lenderRef, String policyRef) {
        var q = em.createNativeQuery("select l.record_ref, l.lender_loan_id, l.borrower_name, l.principal, l.balance,"
                + " l.term_months, l.status, l.policy_ref, l.cover_start, p.amount, p.status from crd_loan l join"
                + " ins_policy p on p.record_ref = l.policy_ref where l.lender_ref = ?1"
                + (policyRef == null ? "" : " and l.policy_ref = ?2") + " order by l.id desc").setParameter(1, lenderRef);
        if (policyRef != null) {
            q.setParameter(2, policyRef);
        }
        return q.getResultList();
    }

    private static Map<String, Object> individualView(Object[] r) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("kind", "INDIVIDUAL_CREDIT");
        v.put("certificateNo", r[7]);
        v.put("schemeRef", null);
        v.put("lenderLoanId", r[1]);
        v.put("borrowerName", r[2]);
        v.put("borrowerIdNumber", null);
        v.put("loanAmount", decimal(r[3]));
        v.put("coverAmount", decimal(r[9]));
        v.put("balance", decimal(r[4]));
        v.put("termMonths", r[5]);
        v.put("benefits", "DEATH");
        v.put("startDate", r[8] == null ? null : date(r[8]));
        v.put("coverEndDate", null);
        v.put("status", "Active".equals(r[10]) ? "ACTIVE" : String.valueOf(r[10]).toUpperCase(java.util.Locale.ROOT));
        v.put("loanRef", r[0]);
        v.put("loanStatus", r[6]);
        return v;
    }

    private static BigDecimal decimal(Object o) {
        return o == null ? null : o instanceof BigDecimal b ? b : new BigDecimal(o.toString());
    }

    private static LocalDate date(Object o) {
        return o instanceof java.sql.Date d ? d.toLocalDate() : o instanceof LocalDate l ? l : LocalDate.parse(o.toString());
    }
}
