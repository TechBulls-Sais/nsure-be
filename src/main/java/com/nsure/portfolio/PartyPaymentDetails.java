package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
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
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Party-level payment details (NS-SH01-005): the bank account or mobile wallet a customer is paid to (claims, refunds)
 * or collected from. A change is sensitive, so it gets the stronger control:
 * <ol>
 *   <li>staff (or the customer in the portal) record the new details with a reason: AWAITING_CODE;</li>
 *   <li>a one-time code goes to the mobile or e-mail <em>already on record</em> (never to a contact the request
 *       supplies) and is entered: AWAITING_APPROVAL;</li>
 *   <li>someone other than the requester, holding APPROVE_PAYMENT_DETAILS, approves it: the details become ACTIVE and
 *       the previous active details of the same purpose are kept as REPLACED. Or they reject it with a reason.</li>
 * </ol>
 * Account numbers are shown masked. The messaging and banking providers stay simulated (one-time code demo mode).
 */
@Service
public class PartyPaymentDetails {

    public static final String AWAITING_CODE = "AWAITING_CODE";
    public static final String AWAITING_APPROVAL = "AWAITING_APPROVAL";
    public static final String ACTIVE = "ACTIVE";
    public static final String REJECTED = "REJECTED";
    public static final String REPLACED = "REPLACED";
    public static final String SUPERSEDED = "SUPERSEDED";
    static final Set<String> PURPOSES = Set.of("PAYOUT", "COLLECTION", "BOTH");
    static final Set<String> METHODS = Set.of("BANK", "MOBILE_WALLET");
    static final Set<String> ACCOUNT_TYPES = Set.of("CURRENT", "SAVINGS", "TRANSMISSION", "WALLET");

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;
    private final Outbox outbox;
    private final WorkflowHistory history;
    private final OneTimeCodes codes;

    public PartyPaymentDetails(EntityManager em, JdbcTemplate jdbc, PlatformSecurityContext security,
            EvidenceChain audit, Outbox outbox, WorkflowHistory history, OneTimeCodes codes) {
        this.em = em;
        this.jdbc = jdbc;
        this.security = security;
        this.audit = audit;
        this.outbox = outbox;
        this.history = history;
        this.codes = codes;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> list(String customerRef) {
        user("READ_CUSTOMER");
        return listFor(customer(customerRef));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> mine(CustomerAccount me) {
        return listFor(me);
    }

    private Map<String, Object> listFor(CustomerAccount c) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("customerRef", c.getRef());
        out.put("accounts", jdbc.queryForList("select record_ref from pty_bank_account where customer_ref = ?"
                + " order by id desc", String.class, c.getRef()).stream().map(this::view).toList());
        out.put("purposes", List.of("PAYOUT", "COLLECTION", "BOTH"));
        out.put("methods", List.of("BANK", "MOBILE_WALLET"));
        return out;
    }

    /** Staff record a customer's new payment details: {purpose, method, institution, branchCode, accountNumber, ...}. */
    @Transactional
    public Map<String, Object> request(String customerRef, JsonNode body) {
        AppUser user = user("UPDATE_CUSTOMER");
        return newRequest(customer(customerRef), body, "STAFF", user.getUsername());
    }

    /** The signed-in customer asks for the same change from the portal; the same code and approval apply. */
    @Transactional
    public Map<String, Object> requestOwn(CustomerAccount me, JsonNode body) {
        return newRequest(me, body, "PORTAL", security.authenticatedUser().getUsername());
    }

    private Map<String, Object> newRequest(CustomerAccount c, JsonNode body, String channel, String actor) {
        String purpose = upper(PartyService.text(body, "purpose"));
        purpose = purpose == null ? "PAYOUT" : purpose;
        if (!PURPOSES.contains(purpose)) {
            throw new IllegalArgumentException("Purpose must be PAYOUT, COLLECTION or BOTH.");
        }
        String method = upper(PartyService.text(body, "method"));
        method = method == null ? "BANK" : method;
        if (!METHODS.contains(method)) {
            throw new IllegalArgumentException("Method must be BANK or MOBILE_WALLET.");
        }
        String institution = required(PartyService.text(body, "institution"), "Name the bank or wallet provider.", 60);
        String account = required(PartyService.text(body, "accountNumber"), "Give the account or wallet number.", 40)
                .replaceAll("\\s", "");
        if (!account.matches("[0-9A-Za-z+-]{5,30}")) {
            throw new IllegalArgumentException("The account or wallet number is 5 to 30 letters, digits, + or -.");
        }
        String holder = PartyService.text(body, "accountHolder");
        holder = holder == null ? c.getName() : cut(holder, 150);
        String branch = PartyService.text(body, "branchCode");
        if ("BANK".equals(method) && (branch == null || !branch.matches("[0-9A-Za-z-]{3,20}"))) {
            throw new IllegalArgumentException("A bank account needs its branch code (3 to 20 letters or digits).");
        }
        String type = upper(PartyService.text(body, "accountType"));
        type = type == null ? ("BANK".equals(method) ? "CURRENT" : "WALLET") : type;
        if (!ACCOUNT_TYPES.contains(type)) {
            throw new IllegalArgumentException("Account type must be CURRENT, SAVINGS, TRANSMISSION or WALLET.");
        }
        String reason = PartyService.text(body, "reason");
        if (reason == null || reason.length() < 5) {
            throw new IllegalArgumentException("Say why the payment details change (at least 5 characters).");
        }
        // The code goes to a contact already on record: a fraudster changing the account cannot also receive it.
        String onRecord = c.getPhone() != null && !c.getPhone().isBlank() ? c.getPhone() : c.getEmail();
        if (onRecord == null || onRecord.isBlank()) {
            throw new IllegalArgumentException(c.getName() + " has no mobile number or e-mail on record to confirm a"
                    + " change of payment details. Record and verify a contact first.");
        }
        String same = jdbc.queryForList("select record_ref from pty_bank_account where customer_ref = ? and"
                + " account_number = ? and status = 'ACTIVE' and purpose = ?", String.class, c.getRef(), account,
                purpose).stream().findFirst().orElse(null);
        if (same != null) {
            throw new IllegalArgumentException("These details are already active as " + same + ".");
        }
        jdbc.update("update pty_bank_account set status = ? where customer_ref = ? and purpose = ? and status in (?, ?)",
                SUPERSEDED, c.getRef(), purpose, AWAITING_CODE, AWAITING_APPROVAL);
        String ref = nextRef();
        jdbc.update("insert into pty_bank_account (record_ref, customer_ref, purpose, method, institution, branch_code,"
                + " account_number, account_holder, account_type, status, reason, channel, code_sent_to, requested_by,"
                + " requested_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", ref, c.getRef(), purpose, method,
                institution, branch, account, holder, type, AWAITING_CODE, cut(reason, 300), channel,
                PartyService.mask(onRecord), actor, LocalDateTime.now());
        OneTimeCodes.Issued issued = codes.issue(OneTimeCodes.Purpose.PAYMENT_DETAILS_CHANGE, ref, onRecord);
        history.record(WorkflowHistory.KYC_REVIEW, c.getRef(), c.getName(), "Payment details change requested", null,
                null, ref + " " + purpose.toLowerCase(Locale.ROOT) + " " + method.toLowerCase(Locale.ROOT) + " "
                        + mask(account) + " via " + channel.toLowerCase(Locale.ROOT) + "; code sent to "
                        + PartyService.mask(onRecord) + " on record", actor);
        audit.record(actor, "Payment details change requested", "Customer", c.getRef(), ref + " · " + mask(account));
        Map<String, Object> out = view(ref);
        out.put("challenge", issued.challenge());
        out.put("codeExpiresAt", String.valueOf(issued.expiresAt()));
        if (issued.demoCode() != null) {
            out.put("demoCode", issued.demoCode());
        }
        return out;
    }

    /** {challenge, code}: the code sent to the contact on record; the change then waits for an approver. */
    @Transactional
    public Map<String, Object> verify(String ref, JsonNode body, CustomerAccount portalCustomer) {
        AppUser user = portalCustomer == null ? user("UPDATE_CUSTOMER") : security.authenticatedUser();
        Map<String, Object> row = view(ref);
        if (portalCustomer != null && !portalCustomer.getRef().equals(row.get("customerRef"))) {
            throw new NotFoundException("Payment details change " + ref + " not found");
        }
        if (!AWAITING_CODE.equals(row.get("status"))) {
            throw new IllegalArgumentException(ref + " is " + row.get("status") + ", not waiting for a code.");
        }
        codes.verify(OneTimeCodes.Purpose.PAYMENT_DETAILS_CHANGE, PartyService.text(body, "challenge"),
                PartyService.text(body, "code"), String.valueOf(row.get("ref")));
        jdbc.update("update pty_bank_account set status = ?, verified_by = ?, verified_at = ? where record_ref = ?",
                AWAITING_APPROVAL, user.getUsername(), LocalDateTime.now(), row.get("ref"));
        CustomerAccount c = customer((String) row.get("customerRef"));
        history.record(WorkflowHistory.KYC_REVIEW, c.getRef(), c.getName(), "Payment details verified", null, null,
                row.get("ref") + ": the code sent to the contact on record was entered; waiting for independent approval",
                user.getUsername());
        return view((String) row.get("ref"));
    }

    /** A second person approves (or rejects with a reason) a verified change. */
    @Transactional
    public Map<String, Object> decide(String ref, boolean approve, JsonNode body) {
        AppUser checker = user("APPROVE_PAYMENT_DETAILS");
        Map<String, Object> row = view(ref);
        if (!AWAITING_APPROVAL.equals(row.get("status"))) {
            throw new IllegalArgumentException(ref + " is " + row.get("status") + ", not waiting for approval.");
        }
        if (checker.getUsername().equalsIgnoreCase((String) row.get("requestedBy"))) {
            throw new NoAuthorizationException("You asked for this change, so another person approves it.");
        }
        String note = PartyService.text(body, "note");
        if (!approve && (note == null || note.length() < 5)) {
            throw new IllegalArgumentException("Say why the change is rejected (at least 5 characters).");
        }
        String customerRef = (String) row.get("customerRef");
        String key = (String) row.get("ref");
        if (approve) {
            String purpose = (String) row.get("purpose");
            List<String> purposes = "BOTH".equals(purpose) ? List.of("PAYOUT", "COLLECTION", "BOTH")
                    : List.of(purpose, "BOTH");
            for (String old : jdbc.queryForList("select record_ref from pty_bank_account where customer_ref = ? and"
                    + " status = 'ACTIVE' and purpose in (?, ?, ?)", String.class, customerRef, purposes.get(0),
                    purposes.get(1), purposes.size() > 2 ? purposes.get(2) : purposes.get(1))) {
                jdbc.update("update pty_bank_account set status = ?, replaced_by_ref = ? where record_ref = ?",
                        REPLACED, key, old);
            }
        }
        jdbc.update("update pty_bank_account set status = ?, decided_by = ?, decided_at = ?, decision_note = ? where"
                + " record_ref = ?", approve ? ACTIVE : REJECTED, checker.getUsername(), LocalDateTime.now(),
                cut(note, 300), key);
        CustomerAccount c = customer(customerRef);
        history.record(WorkflowHistory.KYC_REVIEW, c.getRef(), c.getName(), approve ? "Payment details approved"
                : "Payment details rejected", null, null, key + (note == null ? "" : ": " + note), checker.getUsername());
        audit.record(checker.getUsername(), approve ? "Payment details approved" : "Payment details rejected",
                "Customer", c.getRef(), key + " requested by " + row.get("requestedBy"));
        if (approve) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("customerRef", c.getRef());
            data.put("changed", "PAYMENT_DETAILS");
            outbox.publish(Events.PARTY_UPDATED, c.getRef(), data, checker.getUsername());
        }
        return view(key);
    }

    /** The active payout or collection details of a party, unmasked, for the payment modules; empty when none. */
    @Transactional(readOnly = true)
    public Map<String, Object> activeFor(String customerRef, String purpose) {
        List<Map<String, Object>> rows = jdbc.queryForList("select record_ref, method, institution, branch_code,"
                + " account_number, account_holder from pty_bank_account where customer_ref = ? and status = 'ACTIVE'"
                + " and purpose in (?, 'BOTH') order by id desc", customerRef, purpose);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    private Map<String, Object> view(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select record_ref, customer_ref, purpose, method,"
                + " institution, branch_code, account_number, account_holder, account_type, status, reason, channel,"
                + " code_sent_to, requested_by, requested_at, verified_by, verified_at, decided_by, decided_at,"
                + " decision_note, replaced_by_ref from pty_bank_account where record_ref = ?",
                ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Payment details change " + ref + " not found");
        }
        Map<String, Object> r = rows.get(0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", r.get("record_ref"));
        m.put("customerRef", r.get("customer_ref"));
        m.put("purpose", r.get("purpose"));
        m.put("method", r.get("method"));
        m.put("institution", r.get("institution"));
        m.put("branchCode", r.get("branch_code"));
        m.put("accountNumber", mask(String.valueOf(r.get("account_number"))));
        m.put("accountHolder", r.get("account_holder"));
        m.put("accountType", r.get("account_type"));
        m.put("status", r.get("status"));
        m.put("reason", r.get("reason"));
        m.put("channel", r.get("channel"));
        m.put("codeSentTo", r.get("code_sent_to"));
        m.put("requestedBy", r.get("requested_by"));
        m.put("requestedAt", String.valueOf(r.get("requested_at")));
        m.put("verifiedBy", r.get("verified_by"));
        m.put("verifiedAt", r.get("verified_at") == null ? null : String.valueOf(r.get("verified_at")));
        m.put("decidedBy", r.get("decided_by"));
        m.put("decidedAt", r.get("decided_at") == null ? null : String.valueOf(r.get("decided_at")));
        m.put("decisionNote", r.get("decision_note"));
        m.put("replacedBy", r.get("replaced_by_ref"));
        return m;
    }

    private String nextRef() {
        Integer n = jdbc.queryForObject("select count(*) from pty_bank_account", Integer.class);
        int next = (n == null ? 0 : n) + 1;
        String ref;
        do {
            ref = String.format("BNK-%05d", next++);
        } while (jdbc.queryForObject("select count(*) from pty_bank_account where record_ref = ?", Integer.class,
                ref) > 0);
        return ref;
    }

    private CustomerAccount customer(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("Give the customer reference.");
        }
        return em.createQuery("select c from CustomerAccount c where c.ref = :ref", CustomerAccount.class)
                .setParameter("ref", ref.trim().toUpperCase(Locale.ROOT)).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Customer " + ref + " not found"));
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    static String mask(String account) {
        if (account == null) {
            return null;
        }
        String compact = account.replaceAll("\\s", "");
        return compact.length() <= 4 ? "****" : "****" + compact.substring(compact.length() - 4);
    }

    private static String required(String value, String message, int max) {
        if (value == null) {
            throw new IllegalArgumentException(message);
        }
        if (value.length() > max) {
            throw new IllegalArgumentException("Keep it to " + max + " characters.");
        }
        return value;
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
