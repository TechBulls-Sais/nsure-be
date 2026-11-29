package com.nsure.collections;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyWorkflow;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.otp.OneTimeCodes;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Debit-order and wallet mandate account changes under the same control as party payment details (NS-SH01-005):
 * finance records the new account with a reason; a one-time code goes to the policyholder's contact already on record
 * and is entered; then someone other than the requester, holding APPROVE_PAYMENT_DETAILS, approves it. Only then is
 * the new mandate created and the old one cancelled ("Replaced by …"). Collection runs keep using the old account
 * until the approval.
 */
@Service
public class MandateChanges {

    static final String AWAITING_CODE = "AWAITING_CODE";
    static final String AWAITING_APPROVAL = "AWAITING_APPROVAL";
    static final String APPLIED = "APPLIED";
    static final String REJECTED = "REJECTED";
    static final String SUPERSEDED = "SUPERSEDED";

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final PolicyWorkflow policies;
    private final CollectionRuns runs;
    private final OneTimeCodes codes;
    private final EvidenceChain audit;

    public MandateChanges(EntityManager em, JdbcTemplate jdbc, PlatformSecurityContext security,
            PolicyWorkflow policies, CollectionRuns runs, OneTimeCodes codes, EvidenceChain audit) {
        this.em = em;
        this.jdbc = jdbc;
        this.security = security;
        this.policies = policies;
        this.runs = runs;
        this.codes = codes;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String policyRef) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("READ_FINANCE")) {
            user.validateHasPermissionTo("READ_POLICY");
        }
        return jdbc.queryForList("select record_ref from col_mandate_change where policy_ref = ? order by id desc",
                String.class, policyRef == null ? "" : policyRef.trim()).stream().map(this::view).toList();
    }

    /** {institution, accountNumber, accountHolder?, debitDay?, reason}: a change of the mandate's account. */
    @Transactional
    public Map<String, Object> request(String mandateRef, JsonNode body) {
        AppUser user = user("MANAGE_FINANCE");
        CollectionMandate mandate = em.createQuery("select m from CollectionMandate m where m.ref = :ref",
                        CollectionMandate.class)
                .setParameter("ref", mandateRef).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Mandate " + mandateRef + " not found"));
        if (!mandate.isActive()) {
            throw new ConflictException("Mandate " + mandateRef + " is cancelled; add a new mandate instead.");
        }
        String institution = text(body, "institution");
        institution = institution == null ? mandate.getInstitution() : institution;
        if (institution.length() > 60) {
            throw new IllegalArgumentException("Keep the institution to 60 characters.");
        }
        String account = text(body, "accountNumber");
        if (account == null || !account.replaceAll("\\s", "").matches("[0-9A-Za-z+-]{4,30}")) {
            throw new IllegalArgumentException("Give the new account or wallet number (4 to 30 letters, digits, + or -).");
        }
        account = account.replaceAll("\\s", "");
        if (account.equalsIgnoreCase(mandate.getAccountNumber().replaceAll("\\s", ""))) {
            throw new IllegalArgumentException("That is already the mandate's account.");
        }
        Integer debitDay = mandate.getDebitDay();
        if (body != null && body.hasNonNull("debitDay") && !body.get("debitDay").asText().isBlank()) {
            debitDay = body.get("debitDay").asInt(0);
            if (debitDay < 1 || debitDay > 28) {
                throw new IllegalArgumentException("The debit day must be a day of the month from 1 to 28.");
            }
        }
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 5) {
            throw new IllegalArgumentException("Say why the account changes (at least 5 characters).");
        }
        InsurancePolicy policy = policies.policy(mandate.getPolicyRef());
        String onRecord = contactOnRecord(policy);
        if (onRecord == null) {
            throw new IllegalArgumentException("The policyholder of " + policy.getRef() + " has no mobile number or"
                    + " e-mail on record to confirm a change of collection account.");
        }
        jdbc.update("update col_mandate_change set status = ? where mandate_ref = ? and status in (?, ?)", SUPERSEDED,
                mandate.getRef(), AWAITING_CODE, AWAITING_APPROVAL);
        String ref = nextRef();
        jdbc.update("insert into col_mandate_change (record_ref, mandate_ref, policy_ref, institution, account_number,"
                + " account_holder, debit_day, old_masked, reason, status, code_sent_to, requested_by, requested_at)"
                + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", ref, mandate.getRef(), policy.getRef(), institution,
                account, cut(text(body, "accountHolder"), 150), debitDay, mandate.maskedAccount(), cut(reason, 300),
                AWAITING_CODE, mask(onRecord), user.getUsername(), LocalDateTime.now());
        OneTimeCodes.Issued issued = codes.issue(OneTimeCodes.Purpose.PAYMENT_DETAILS_CHANGE, ref, onRecord);
        audit.record(user.getUsername(), "Mandate account change requested", "Policy", policy.getRef(),
                ref + " · " + mandate.maskedAccount() + " → " + CollectionMandate.mask(account));
        Map<String, Object> out = view(ref);
        out.put("challenge", issued.challenge());
        if (issued.demoCode() != null) {
            out.put("demoCode", issued.demoCode());
        }
        return out;
    }

    /** {challenge, code} sent to the policyholder's contact on record. */
    @Transactional
    public Map<String, Object> verify(String ref, JsonNode body) {
        AppUser user = user("MANAGE_FINANCE");
        Map<String, Object> row = view(ref);
        if (!AWAITING_CODE.equals(row.get("status"))) {
            throw new IllegalArgumentException(ref + " is " + row.get("status") + ", not waiting for a code.");
        }
        codes.verify(OneTimeCodes.Purpose.PAYMENT_DETAILS_CHANGE, text(body, "challenge"), text(body, "code"),
                (String) row.get("ref"));
        jdbc.update("update col_mandate_change set status = ?, verified_at = ? where record_ref = ?", AWAITING_APPROVAL,
                LocalDateTime.now(), row.get("ref"));
        audit.record(user.getUsername(), "Mandate account change verified", "Policy", (String) row.get("policyRef"),
                row.get("ref") + ": code entered");
        return view((String) row.get("ref"));
    }

    /** Someone other than the requester approves: the new mandate replaces the old one. Or rejects with a note. */
    @Transactional
    public Map<String, Object> decide(String ref, boolean approve, JsonNode body) {
        AppUser checker = user("APPROVE_PAYMENT_DETAILS");
        Map<String, Object> row = view(ref);
        if (!AWAITING_APPROVAL.equals(row.get("status"))) {
            throw new IllegalArgumentException(ref + " is " + row.get("status") + ", not waiting for approval.");
        }
        if (checker.getUsername().equalsIgnoreCase((String) row.get("requestedBy"))) {
            throw new NoAuthorizationException("You asked for this account change, so another person approves it.");
        }
        String note = text(body, "note");
        if (!approve && (note == null || note.length() < 5)) {
            throw new IllegalArgumentException("Say why the change is rejected (at least 5 characters).");
        }
        String key = (String) row.get("ref");
        String newMandate = null;
        if (approve) {
            CollectionMandate old = em.createQuery("select m from CollectionMandate m where m.ref = :ref",
                    CollectionMandate.class).setParameter("ref", row.get("mandateRef")).getSingleResult();
            if (!old.isActive()) {
                throw new ConflictException("Mandate " + old.getRef() + " was cancelled meanwhile; nothing to change.");
            }
            Map<String, Object> raw = jdbc.queryForMap("select institution, account_number, account_holder, debit_day"
                    + " from col_mandate_change where record_ref = ?", key);
            Object day = raw.get("debit_day");
            CollectionMandate created = runs.create(policies.policy(old.getPolicyRef()), old.getChannel(),
                    String.valueOf(raw.get("institution")), String.valueOf(raw.get("account_number")),
                    raw.get("account_holder") == null ? old.getAccountHolder() : String.valueOf(raw.get("account_holder")),
                    day == null ? null : ((Number) day).intValue(), CollectionMandate.FROM_STAFF, checker.getUsername());
            newMandate = created.getRef();
        }
        jdbc.update("update col_mandate_change set status = ?, decided_by = ?, decided_at = ?, decision_note = ?,"
                + " new_mandate_ref = ? where record_ref = ?", approve ? APPLIED : REJECTED, checker.getUsername(),
                LocalDateTime.now(), cut(note, 300), newMandate, key);
        audit.record(checker.getUsername(), approve ? "Mandate account change approved" : "Mandate account change rejected",
                "Policy", (String) row.get("policyRef"), key + " requested by " + row.get("requestedBy")
                        + (newMandate == null ? "" : " · new mandate " + newMandate));
        return view(key);
    }

    private String contactOnRecord(InsurancePolicy policy) {
        List<Map<String, Object>> rows = jdbc.queryForList("select c.phone, c.email from ins_customer c join ins_policy p"
                + " on c.record_ref = p.customer_ref where p.record_ref = ?", policy.getRef());
        if (rows.isEmpty()) {
            return null;
        }
        Object phone = rows.get(0).get("phone");
        Object email = rows.get(0).get("email");
        if (phone != null && !phone.toString().isBlank()) {
            return phone.toString();
        }
        return email != null && !email.toString().isBlank() ? email.toString() : null;
    }

    private Map<String, Object> view(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select record_ref, mandate_ref, policy_ref, institution,"
                + " account_number, account_holder, debit_day, old_masked, reason, status, code_sent_to, requested_by,"
                + " requested_at, verified_at, decided_by, decided_at, decision_note, new_mandate_ref from"
                + " col_mandate_change where record_ref = ?", ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Mandate change " + ref + " not found");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", r.get("record_ref"));
        m.put("mandateRef", r.get("mandate_ref"));
        m.put("policyRef", r.get("policy_ref"));
        m.put("institution", r.get("institution"));
        m.put("accountMasked", CollectionMandate.mask(String.valueOf(r.get("account_number"))));
        m.put("previousAccountMasked", r.get("old_masked"));
        m.put("accountHolder", r.get("account_holder"));
        m.put("debitDay", r.get("debit_day"));
        m.put("reason", r.get("reason"));
        m.put("status", r.get("status"));
        m.put("codeSentTo", r.get("code_sent_to"));
        m.put("requestedBy", r.get("requested_by"));
        m.put("requestedAt", String.valueOf(r.get("requested_at")));
        m.put("verifiedAt", r.get("verified_at") == null ? null : String.valueOf(r.get("verified_at")));
        m.put("decidedBy", r.get("decided_by"));
        m.put("decidedAt", r.get("decided_at") == null ? null : String.valueOf(r.get("decided_at")));
        m.put("decisionNote", r.get("decision_note"));
        m.put("newMandateRef", r.get("new_mandate_ref"));
        return m;
    }

    private String nextRef() {
        Integer n = jdbc.queryForObject("select count(*) from col_mandate_change", Integer.class);
        int next = (n == null ? 0 : n) + 1;
        String ref;
        do {
            ref = String.format("MCH-%05d", next++);
        } while (jdbc.queryForObject("select count(*) from col_mandate_change where record_ref = ?", Integer.class,
                ref) > 0);
        return ref;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static String mask(String value) {
        if (value == null) {
            return null;
        }
        int at = value.indexOf('@');
        if (at > 0) {
            return value.substring(0, Math.min(2, at)) + "***" + value.substring(at);
        }
        String compact = value.replaceAll("\\s+", "");
        return compact.length() <= 3 ? "***" : "*".repeat(compact.length() - 3) + compact.substring(compact.length() - 3);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
