package com.nsure.distribution;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.common.exception.ConflictException;
import com.nsure.common.exception.NotFoundException;
import com.nsure.integration.Events;
import com.nsure.integration.Outbox;
import com.nsure.security.domain.AppUser;
import com.nsure.security.exception.NoAuthorizationException;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * The commission structure around the ledger (SH06):
 * <ul>
 *   <li><b>Overrides</b> (NS-SH06-004): an upline intermediary earns a percentage of its downline's premiums. Proposed
 *       by one person, approved by another, and only if the highest product rate plus the overrides in the chain stays
 *       within the maximum permitted total ({@link CommissionCaps}).</li>
 *   <li><b>Persistency</b> (NS-SH06-004, RFP-PERS): versioned terms (approved by someone other than the proposer), a
 *       run that measures each intermediary's 13-month persistency on the cohort issued a year before, and posting of
 *       the resulting bonus or clawback lines by a second person. The seeded terms are DEMO TERMS awaiting D08.</li>
 *   <li><b>Licence and appointment evidence</b> (NS-SH06-001): documents held against the intermediary, verified by a
 *       second person; a verified appointment letter moves the appointment expiry. Files are not malware-scanned (no
 *       scanner ships) and are recorded as such.</li>
 *   <li><b>Reconciliation</b> (NS-SH06-006): the commission ledger against the subledger journals and the payment
 *       batches against the (simulated) bank settlement.</li>
 *   <li><b>Downline</b> (NS-SH06-006): an intermediary's hierarchy below it, for staff and for its own portal.</li>
 * </ul>
 */
@Service
public class CommissionStructure {

    static final Set<String> BASES = Set.of(Commission.INITIAL, Commission.RENEWAL, "BOTH");
    static final Set<String> EVIDENCE_KINDS = Set.of("LICENCE", "APPOINTMENT", "FIT_AND_PROPER", "INDEMNITY_COVER");
    static final long MAX_EVIDENCE_BYTES = 5L * 1024 * 1024;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final PlatformSecurityContext security;
    private final CommissionCaps caps;
    private final Outbox outbox;

    public CommissionStructure(EntityManager em, JdbcTemplate jdbc, PlatformSecurityContext security,
            CommissionCaps caps, Outbox outbox) {
        this.em = em;
        this.jdbc = jdbc;
        this.security = security;
        this.caps = caps;
        this.outbox = outbox;
    }

    // ── overrides ────────────────────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> overrides() {
        user("READ_DISTRIBUTION");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("overrides", jdbc.queryForList("select o.*, i.name as intermediary_name from dist_commission_override o"
                + " left join dist_intermediary i on i.record_ref = o.intermediary_ref order by o.id desc").stream()
                .map(CommissionStructure::camel).toList());
        out.put("maxInitialPercent", caps.max(Commission.INITIAL));
        out.put("maxRenewalPercent", caps.max(Commission.RENEWAL));
        out.put("capsNote", "Demo maxima awaiting decision D08 (nsure.distribution.max-initial-percent / max-renewal-percent).");
        return out;
    }

    /** {intermediaryRef (the upline), product?, basis INITIAL|RENEWAL|BOTH, ratePercent, effectiveFrom?, reason}. */
    @Transactional
    public Map<String, Object> proposeOverride(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        Intermediary upline = intermediary(text(body, "intermediaryRef"));
        String product = text(body, "product");
        if (product != null && em.createQuery("select count(p) from InsuranceProduct p where p.name = :n", Long.class)
                .setParameter("n", product).getSingleResult() == 0) {
            throw new IllegalArgumentException("Unknown product " + product + ".");
        }
        String basis = upper(text(body, "basis"));
        basis = basis == null ? Commission.INITIAL : basis;
        if (!BASES.contains(basis)) {
            throw new IllegalArgumentException("Basis must be INITIAL, RENEWAL or BOTH.");
        }
        BigDecimal rate = percent(body, "ratePercent");
        if (rate.signum() <= 0) {
            throw new IllegalArgumentException("An override rate must be above zero.");
        }
        LocalDate from = date(text(body, "effectiveFrom"), com.nsure.common.BusinessTime.today());
        String reason = text(body, "reason");
        if (reason == null || reason.length() < 5) {
            throw new IllegalArgumentException("Say why the override is paid (at least 5 characters).");
        }
        if (em.createQuery("select count(i) from Intermediary i where i.parent = :p", Long.class)
                .setParameter("p", upline).getSingleResult() == 0) {
            throw new IllegalArgumentException(upline.getName() + " has no downline; an override is paid on business"
                    + " written below them in the hierarchy.");
        }
        String ref = nextRef("OVR-", "dist_commission_override");
        jdbc.update("insert into dist_commission_override (record_ref, intermediary_ref, product, basis, rate_percent,"
                + " effective_from, status, reason, proposed_by, proposed_at) values (?, ?, ?, ?, ?, ?, 'PROPOSED', ?, ?, ?)",
                ref, upline.getRef(), product, basis, rate, from, cut(reason, 300), user.getUsername(), LocalDateTime.now());
        return override(ref);
    }

    /** A second person approves (the maximum-total check runs again) or rejects {note}. */
    @Transactional
    public Map<String, Object> decideOverride(String ref, boolean approve, JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        Map<String, Object> row = override(ref);
        if (!"PROPOSED".equals(row.get("status"))) {
            throw new ConflictException(ref + " is " + row.get("status") + ", not waiting for a decision.");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(row.get("proposedBy")))) {
            throw new NoAuthorizationException("You proposed override " + ref + "; someone else decides it.");
        }
        String note = text(body, "note");
        if (!approve && (note == null || note.length() < 5)) {
            throw new IllegalArgumentException("Say why the override is rejected (at least 5 characters).");
        }
        if (approve) {
            requireOverrideWithinCaps(row);
        }
        jdbc.update("update dist_commission_override set status = ?, decided_by = ?, decided_at = ?, decision_note = ?"
                + " where record_ref = ?", approve ? "APPROVED" : "REJECTED", user.getUsername(), LocalDateTime.now(),
                cut(note, 300), row.get("recordRef"));
        return override(String.valueOf(row.get("recordRef")));
    }

    /** {effectiveTo}: an approved override ends on a date (it is never edited or deleted). */
    @Transactional
    public Map<String, Object> endOverride(String ref, JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        Map<String, Object> row = override(ref);
        if (!"APPROVED".equals(row.get("status"))) {
            throw new ConflictException(ref + " is " + row.get("status") + "; only an approved override is ended.");
        }
        LocalDate to = date(text(body, "effectiveTo"), com.nsure.common.BusinessTime.today());
        jdbc.update("update dist_commission_override set effective_to = ?, decision_note = ? where record_ref = ?", to,
                cut("Ended from " + to + " by " + user.getUsername(), 300), row.get("recordRef"));
        return override(String.valueOf(row.get("recordRef")));
    }

    /**
     * NS-SH06-004 maximum-total check at configuration time: for every product the override reaches, the highest
     * rate any rule in force pays to the downline, plus every approved override in the chain, plus this one.
     */
    private void requireOverrideWithinCaps(Map<String, Object> row) {
        Intermediary upline = intermediary(String.valueOf(row.get("intermediaryRef")));
        BigDecimal rate = new BigDecimal(String.valueOf(row.get("ratePercent")));
        String basis = String.valueOf(row.get("basis"));
        String product = (String) row.get("product");
        List<String> bases = "BOTH".equals(basis) ? List.of(Commission.INITIAL, Commission.RENEWAL) : List.of(basis);
        LocalDate today = com.nsure.common.BusinessTime.today();
        for (String b : bases) {
            String column = Commission.INITIAL.equals(b) ? "initial_rate_percent" : "renewal_rate_percent";
            BigDecimal highest = jdbc.queryForObject("select coalesce(max(" + column + "), 0) from dist_commission_rule"
                    + " where effective_from <= ?" + (product == null ? "" : " and product = ?"), BigDecimal.class,
                    product == null ? new Object[] {today} : new Object[] {today, product});
            BigDecimal chain = BigDecimal.ZERO;
            Intermediary up = upline.getParent();
            int depth = 0;
            while (up != null && depth++ < 5) {
                BigDecimal other = jdbc.queryForObject("select coalesce(max(rate_percent), 0) from dist_commission_override"
                        + " where intermediary_ref = ? and status = 'APPROVED' and basis in (?, 'BOTH') and"
                        + " (effective_to is null or effective_to >= ?)", BigDecimal.class, up.getRef(), b, today);
                chain = chain.add(other);
                up = up.getParent();
            }
            BigDecimal total = highest.add(chain).add(rate);
            if (total.compareTo(caps.max(b)) > 0) {
                throw new IllegalArgumentException("With the highest " + b.toLowerCase(Locale.ROOT) + " rate of "
                        + highest.toPlainString() + "%" + (chain.signum() == 0 ? "" : " and " + chain.toPlainString()
                        + "% of overrides above")
                        + ", this override takes the total to " + total.toPlainString() + "%, above the maximum permitted "
                        + caps.max(b).toPlainString() + "%.");
            }
        }
    }

    private Map<String, Object> override(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from dist_commission_override where record_ref = ?",
                ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Override " + ref + " not found");
        }
        return camel(rows.get(0));
    }

    // ── persistency (RFP-PERS) ───────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> persistency() {
        user("READ_DISTRIBUTION");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("terms", jdbc.queryForList("select * from dist_persistency_terms order by version_no desc").stream()
                .map(CommissionStructure::camel).toList());
        List<Map<String, Object>> runs = new ArrayList<>();
        for (Map<String, Object> run : jdbc.queryForList("select * from dist_persistency_run order by id desc")) {
            Map<String, Object> view = camel(run);
            view.put("measures", jdbc.queryForList("select m.*, i.name as intermediary_name from dist_persistency_measure m"
                    + " left join dist_intermediary i on i.record_ref = m.intermediary_ref where m.run_id = ? order by"
                    + " m.intermediary_ref", run.get("id")).stream().map(CommissionStructure::camel).toList());
            runs.add(view);
        }
        out.put("runs", runs);
        return out;
    }

    /** {measureMonths, cohortMonths, minPolicies, bonusThresholdPercent, bonusPercent, clawbackThresholdPercent, ...}. */
    @Transactional
    public Map<String, Object> proposeTerms(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        int measure = integer(body, "measureMonths", 13, 1, 60);
        int cohort = integer(body, "cohortMonths", 12, 1, 24);
        int min = integer(body, "minPolicies", 1, 1, 1000);
        BigDecimal bonusAt = percent(body, "bonusThresholdPercent");
        BigDecimal bonus = percent(body, "bonusPercent");
        BigDecimal clawAt = percent(body, "clawbackThresholdPercent");
        BigDecimal claw = percent(body, "clawbackPercent");
        if (clawAt.compareTo(bonusAt) >= 0) {
            throw new IllegalArgumentException("The clawback threshold must be below the bonus threshold.");
        }
        Integer latest = jdbc.queryForObject("select max(version_no) from dist_persistency_terms", Integer.class);
        int version = latest == null ? 1 : latest + 1;
        jdbc.update("insert into dist_persistency_terms (version_no, measure_months, cohort_months, min_policies,"
                + " bonus_threshold_percent, bonus_percent, clawback_threshold_percent, clawback_percent, status, note,"
                + " proposed_by, proposed_at) values (?, ?, ?, ?, ?, ?, ?, ?, 'PROPOSED', ?, ?, ?)", version, measure,
                cohort, min, bonusAt, bonus, clawAt, claw, cut(text(body, "note"), 300), user.getUsername(),
                LocalDateTime.now());
        return camel(jdbc.queryForMap("select * from dist_persistency_terms where version_no = ?", version));
    }

    @Transactional
    public Map<String, Object> approveTerms(int version) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        List<Map<String, Object>> rows = jdbc.queryForList("select * from dist_persistency_terms where version_no = ?",
                version);
        if (rows.isEmpty()) {
            throw new NotFoundException("Persistency terms v" + version + " not found");
        }
        Map<String, Object> row = rows.get(0);
        if (!"PROPOSED".equals(row.get("status"))) {
            throw new ConflictException("Terms v" + version + " are " + row.get("status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(row.get("proposed_by")))) {
            throw new NoAuthorizationException("You proposed these terms; someone else approves them.");
        }
        jdbc.update("update dist_persistency_terms set status = 'SUPERSEDED' where status = 'APPROVED'");
        jdbc.update("update dist_persistency_terms set status = 'APPROVED', approved_by = ?, approved_at = ? where"
                + " version_no = ?", user.getUsername(), LocalDateTime.now(), version);
        return camel(jdbc.queryForMap("select * from dist_persistency_terms where version_no = ?", version));
    }

    /**
     * {asOf?}: measures every intermediary's persistency under the approved terms. The cohort is the policies whose
     * cover started in the {@code cohortMonths} ending {@code measureMonths} before asOf; a policy persists when it is
     * still in force, or ended only after {@code measureMonths}. Bonus or clawback is a share of the initial
     * commission earned on that cohort. Nothing is posted until someone else posts the run.
     */
    @Transactional
    public Map<String, Object> runPersistency(JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        List<Map<String, Object>> termsRows = jdbc.queryForList("select * from dist_persistency_terms where status ="
                + " 'APPROVED' order by version_no desc");
        if (termsRows.isEmpty()) {
            throw new IllegalArgumentException("No approved persistency terms: persistency-linked commission needs"
                    + " approved terms (decision D08).");
        }
        Map<String, Object> terms = termsRows.get(0);
        LocalDate asOf = date(text(body, "asOf"), com.nsure.common.BusinessTime.today());
        int measure = ((Number) terms.get("measure_months")).intValue();
        int cohortMonths = ((Number) terms.get("cohort_months")).intValue();
        LocalDate cohortTo = asOf.minusMonths(measure);
        LocalDate cohortFrom = cohortTo.minusMonths(cohortMonths).plusDays(1);
        String ref = nextRef("PRS-", "dist_persistency_run");
        jdbc.update("insert into dist_persistency_run (record_ref, as_of, terms_version, cohort_from, cohort_to, status,"
                + " run_by, run_at) values (?, ?, ?, ?, ?, 'CALCULATED', ?, ?)", ref, asOf, terms.get("version_no"),
                cohortFrom, cohortTo, user.getUsername(), LocalDateTime.now());
        Long runId = jdbc.queryForObject("select id from dist_persistency_run where record_ref = ?", Long.class, ref);
        // The writing intermediary of each cohort policy: its earliest applied assignment.
        Map<String, List<Map<String, Object>>> byIntermediary = new LinkedHashMap<>();
        for (Map<String, Object> p : jdbc.queryForList("select p.record_ref, p.status, p.cover_start_date,"
                + " p.terminated_on, (select min(i.record_ref) from dist_policy_assignment a join dist_intermediary i"
                + " on i.id = a.intermediary_id where a.policy_ref = p.record_ref and a.status = 'APPLIED' and"
                + " a.effective_from = (select min(b.effective_from) from dist_policy_assignment b where b.policy_ref ="
                + " p.record_ref and b.status = 'APPLIED')) as writer from ins_policy p where p.cover_start_date"
                + " between ? and ?", cohortFrom, cohortTo)) {
            if (p.get("writer") != null) {
                byIntermediary.computeIfAbsent(String.valueOf(p.get("writer")), k -> new ArrayList<>()).add(p);
            }
        }
        BigDecimal bonusAt = (BigDecimal) terms.get("bonus_threshold_percent");
        BigDecimal clawAt = (BigDecimal) terms.get("clawback_threshold_percent");
        BigDecimal bonus = (BigDecimal) terms.get("bonus_percent");
        BigDecimal claw = (BigDecimal) terms.get("clawback_percent");
        int min = ((Number) terms.get("min_policies")).intValue();
        for (Map.Entry<String, List<Map<String, Object>>> e : byIntermediary.entrySet()) {
            int issued = e.getValue().size();
            int inForce = 0;
            List<String> refs = new ArrayList<>();
            for (Map<String, Object> p : e.getValue()) {
                refs.add(String.valueOf(p.get("record_ref")));
                LocalDate start = toDate(p.get("cover_start_date"));
                LocalDate ended = toDate(p.get("terminated_on"));
                boolean live = Set.of("Active", "Grace", "Paid-up", "Reinstated").contains(String.valueOf(p.get("status")));
                if (live || (ended != null && !ended.isBefore(start.plusMonths(measure)))) {
                    inForce++;
                }
            }
            BigDecimal pct = BigDecimal.valueOf(inForce * 100L).divide(BigDecimal.valueOf(issued), 2, RoundingMode.HALF_UP);
            BigDecimal basis = BigDecimal.ZERO;
            for (String policy : refs) {
                BigDecimal earned = jdbc.queryForObject("select coalesce(sum(c.amount), 0) from dist_commission c join"
                        + " dist_intermediary i on i.id = c.intermediary_id where i.record_ref = ? and c.policy_ref = ?"
                        + " and c.basis = 'INITIAL'", BigDecimal.class, e.getKey(), policy);
                basis = basis.add(earned);
            }
            String outcome;
            BigDecimal adjustment = BigDecimal.ZERO;
            String detail;
            if (issued < min) {
                outcome = "INSUFFICIENT";
                detail = issued + " cohort policies, below the minimum of " + min;
            } else if (pct.compareTo(bonusAt) >= 0) {
                outcome = "BONUS";
                adjustment = basis.multiply(bonus).divide(HUNDRED, 2, RoundingMode.HALF_UP);
                detail = pct.toPlainString() + "% ≥ " + bonusAt.toPlainString() + "%: bonus " + bonus.toPlainString()
                        + "% of initial commission " + basis.toPlainString();
            } else if (pct.compareTo(clawAt) < 0) {
                outcome = "CLAWBACK";
                adjustment = basis.multiply(claw).divide(HUNDRED, 2, RoundingMode.HALF_UP).negate();
                detail = pct.toPlainString() + "% < " + clawAt.toPlainString() + "%: clawback " + claw.toPlainString()
                        + "% of initial commission " + basis.toPlainString();
            } else {
                outcome = "NONE";
                detail = pct.toPlainString() + "% between the thresholds: no adjustment";
            }
            jdbc.update("insert into dist_persistency_measure (run_id, intermediary_ref, issued_count, in_force_count,"
                    + " persistency_percent, outcome, basis_amount, adjustment_amount, detail) values (?, ?, ?, ?, ?, ?,"
                    + " ?, ?, ?)", runId, e.getKey(), issued, inForce, pct, outcome, basis, adjustment,
                    cut(detail + " · policies " + String.join(", ", refs), 500));
        }
        return run(ref);
    }

    /** Someone other than who ran it posts the run: each bonus or clawback becomes a commission ledger line. */
    @Transactional
    public Map<String, Object> postRun(String ref) {
        AppUser user = user("PAY_COMMISSION");
        Map<String, Object> run = run(ref);
        if (!"CALCULATED".equals(run.get("status"))) {
            throw new ConflictException(ref + " is already " + run.get("status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(run.get("runBy")))) {
            throw new NoAuthorizationException("You ran " + ref + "; someone else posts it.");
        }
        Long runId = ((Number) run.get("id")).longValue();
        for (Map<String, Object> m : jdbc.queryForList("select * from dist_persistency_measure where run_id = ? and"
                + " adjustment_amount <> 0", runId)) {
            Intermediary intermediary = intermediary(String.valueOf(m.get("intermediary_ref")));
            BigDecimal amount = (BigDecimal) m.get("adjustment_amount");
            BigDecimal basis = (BigDecimal) m.get("basis_amount");
            BigDecimal rate = basis.signum() == 0 ? BigDecimal.ZERO
                    : amount.abs().multiply(HUNDRED).divide(basis.abs(), 2, RoundingMode.HALF_UP);
            Commission line = Commission.persistency(intermediary, String.valueOf(run.get("recordRef")),
                    "PERS:" + run.get("recordRef") + ":" + intermediary.getRef(), basis, rate, amount,
                    "Persistency " + m.get("outcome").toString().toLowerCase(Locale.ROOT) + " (run " + run.get("recordRef")
                            + ", terms v" + run.get("termsVersion") + "): " + m.get("detail"));
            em.persist(line);
            em.flush();
            line.numbered();
            jdbc.update("update dist_persistency_measure set commission_ref = ? where id = ?", line.getRef(), m.get("id"));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("commissionRef", line.getRef());
            data.put("intermediaryRef", intermediary.getRef());
            data.put("policyRef", line.getPolicyRef());
            data.put("product", line.getProduct());
            data.put("amount", amount.abs().toPlainString());
            outbox.publish(amount.signum() > 0 ? Events.COMMISSION_ACCRUED : Events.COMMISSION_REVERSED, line.getRef(),
                    data, user.getUsername());
        }
        jdbc.update("update dist_persistency_run set status = 'POSTED', posted_by = ?, posted_at = ? where id = ?",
                user.getUsername(), LocalDateTime.now(), runId);
        return run(ref);
    }

    private Map<String, Object> run(String ref) {
        List<Map<String, Object>> rows = jdbc.queryForList("select * from dist_persistency_run where record_ref = ?",
                ref == null ? "" : ref.trim().toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) {
            throw new NotFoundException("Persistency run " + ref + " not found");
        }
        Map<String, Object> view = camel(rows.get(0));
        view.put("id", rows.get(0).get("id"));
        view.put("measures", jdbc.queryForList("select * from dist_persistency_measure where run_id = ? order by"
                + " intermediary_ref", rows.get(0).get("id")).stream().map(CommissionStructure::camel).toList());
        return view;
    }

    // ── licence and appointment evidence (NS-SH06-001) ───────────────────────────────────────────

    @Transactional(readOnly = true)
    public Map<String, Object> evidence(String intermediaryRef) {
        user("READ_DISTRIBUTION");
        Intermediary intermediary = intermediary(intermediaryRef);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("intermediaryRef", intermediary.getRef());
        out.put("licenceNumber", intermediary.getLicenceNumber());
        out.put("appointmentExpiry", intermediary.getAppointmentExpiry());
        out.put("documents", jdbc.queryForList("select id, kind, reference_no, issued_on, expires_on, file_name,"
                + " content_type, size_bytes, sha256, status, uploaded_by, uploaded_at, decided_by, decided_at,"
                + " decision_note from dist_licence_evidence where intermediary_ref = ? order by id desc",
                intermediary.getRef()).stream().map(CommissionStructure::camel).toList());
        out.put("evidenceStatus", evidenceStatus(intermediary.getRef()));
        out.put("kinds", List.of("LICENCE", "APPOINTMENT", "FIT_AND_PROPER", "INDEMNITY_COVER"));
        return out;
    }

    /** CURRENT when a verified licence and appointment are both unexpired; else what is missing. */
    public String evidenceStatus(String intermediaryRef) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        List<String> missing = new ArrayList<>();
        for (String kind : List.of("LICENCE", "APPOINTMENT")) {
            Integer ok = jdbc.queryForObject("select count(*) from dist_licence_evidence where intermediary_ref = ? and"
                    + " kind = ? and status = 'VERIFIED' and (expires_on is null or expires_on >= ?)", Integer.class,
                    intermediaryRef, kind, today);
            if (ok == null || ok == 0) {
                missing.add(kind.toLowerCase(Locale.ROOT));
            }
        }
        return missing.isEmpty() ? "CURRENT" : "MISSING " + String.join(" and ", missing);
    }

    @Transactional
    public Map<String, Object> upload(String intermediaryRef, MultipartFile file, String kind, String referenceNo,
            String issuedOn, String expiresOn) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        Intermediary intermediary = intermediary(intermediaryRef);
        String k = upper(kind == null || kind.isBlank() ? "LICENCE" : kind.trim());
        if (!EVIDENCE_KINDS.contains(k)) {
            throw new IllegalArgumentException("Evidence kind must be LICENCE, APPOINTMENT, FIT_AND_PROPER or"
                    + " INDEMNITY_COVER.");
        }
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Attach the evidence document.");
        }
        if (file.getSize() > MAX_EVIDENCE_BYTES) {
            throw new IllegalArgumentException("Evidence documents are limited to 5 MB.");
        }
        String type = file.getContentType() == null ? "application/octet-stream" : file.getContentType();
        if (!Set.of("application/pdf", "image/png", "image/jpeg").contains(type)) {
            throw new IllegalArgumentException("Upload a PDF, PNG or JPEG.");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException("The file could not be read.");
        }
        LocalDate issued = date(issuedOn, null);
        LocalDate expires = date(expiresOn, null);
        if (issued != null && expires != null && expires.isBefore(issued)) {
            throw new IllegalArgumentException("The expiry date is before the issue date.");
        }
        String name = file.getOriginalFilename() == null ? "evidence" : file.getOriginalFilename();
        jdbc.update("insert into dist_licence_evidence (intermediary_ref, kind, reference_no, issued_on, expires_on,"
                + " file_name, content_type, size_bytes, sha256, content, status, uploaded_by, uploaded_at) values (?, ?,"
                + " ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)", intermediary.getRef(), k, cut(referenceNo, 60), issued,
                expires, cut(name, 200), type, (long) bytes.length, sha256(bytes), bytes, user.getUsername(),
                LocalDateTime.now());
        return evidence(intermediary.getRef());
    }

    /** A second person verifies (a verified appointment letter moves the appointment expiry) or rejects {note}. */
    @Transactional
    public Map<String, Object> decideEvidence(long id, boolean verify, JsonNode body) {
        AppUser user = user("MANAGE_DISTRIBUTION");
        List<Map<String, Object>> rows = jdbc.queryForList("select intermediary_ref, kind, status, uploaded_by,"
                + " expires_on from dist_licence_evidence where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Evidence " + id + " not found");
        }
        Map<String, Object> row = rows.get(0);
        if (!"PENDING".equals(row.get("status"))) {
            throw new ConflictException("Evidence " + id + " is already " + row.get("status") + ".");
        }
        if (user.getUsername().equalsIgnoreCase(String.valueOf(row.get("uploaded_by")))) {
            throw new NoAuthorizationException("You uploaded this evidence; someone else verifies it.");
        }
        String note = text(body, "note");
        if (!verify && (note == null || note.length() < 5)) {
            throw new IllegalArgumentException("Say why the evidence is rejected (at least 5 characters).");
        }
        jdbc.update("update dist_licence_evidence set status = ?, decided_by = ?, decided_at = ?, decision_note = ? where"
                + " id = ?", verify ? "VERIFIED" : "REJECTED", user.getUsername(), LocalDateTime.now(),
                cut(note == null ? (verify ? "Checked against the regulator's register (unscanned file)" : null) : note,
                        300), id);
        String ref = String.valueOf(row.get("intermediary_ref"));
        LocalDate expires = toDate(row.get("expires_on"));
        if (verify && "APPOINTMENT".equals(row.get("kind")) && expires != null) {
            Intermediary intermediary = intermediary(ref);
            if (expires.isAfter(intermediary.getAppointmentExpiry())) {
                intermediary.update(intermediary.getName(), intermediary.getLicenceNumber(), expires,
                        intermediary.getEmail(), intermediary.getMobile(), user.getUsername());
            }
        }
        return evidence(ref);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> evidenceFile(long id) {
        user("READ_DISTRIBUTION");
        List<Map<String, Object>> rows = jdbc.queryForList("select file_name, content_type, content, sha256 from"
                + " dist_licence_evidence where id = ?", id);
        if (rows.isEmpty()) {
            throw new NotFoundException("Evidence " + id + " not found");
        }
        Map<String, Object> row = rows.get(0);
        Object content = row.get("content");
        byte[] bytes;
        if (content instanceof byte[] b) {
            bytes = b;
        } else if (content instanceof java.sql.Blob blob) {
            try {
                bytes = blob.getBytes(1, (int) blob.length());
            } catch (java.sql.SQLException ex) {
                throw new IllegalStateException(ex);
            }
        } else {
            bytes = new byte[0];
        }
        if (!sha256(bytes).equals(row.get("sha256"))) {
            throw new IllegalStateException("Evidence " + id + " no longer matches its recorded hash.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fileName", row.get("file_name"));
        out.put("contentType", row.get("content_type"));
        out.put("bytes", bytes);
        return out;
    }

    // ── reconciliation (NS-SH06-006) ─────────────────────────────────────────────────────────────

    /**
     * The commission ledger against the subledger and the bank, for lines created between {@code from} and {@code to}:
     * every accrual or clawback line needs a journal of the same amount (CommissionAccrued / CommissionReversed), every
     * paid statement a CommissionPaid journal, and every released batch a bank settlement equal to its control total
     * and to the sum of its statements. Breaks are listed; nothing is changed.
     */
    @Transactional(readOnly = true)
    public Map<String, Object> reconciliation(String fromText, String toText) {
        AppUser user = security.authenticatedUser();
        if (!user.hasPermissionTo("READ_FINANCE")) {
            user.validateHasPermissionTo("READ_DISTRIBUTION");
        }
        LocalDate to = date(toText, com.nsure.common.BusinessTime.today());
        LocalDate from = date(fromText, to.minusMonths(1));
        LocalDateTime start = from.atStartOfDay();
        LocalDateTime end = to.plusDays(1).atStartOfDay();
        List<Map<String, Object>> breaks = new ArrayList<>();
        BigDecimal ledgerAccrued = BigDecimal.ZERO;
        BigDecimal ledgerReversed = BigDecimal.ZERO;
        BigDecimal journalAccrued = BigDecimal.ZERO;
        BigDecimal journalReversed = BigDecimal.ZERO;
        int matched = 0;
        Map<String, BigDecimal> journals = new LinkedHashMap<>();
        for (Map<String, Object> j : jdbc.queryForList("select source_ref, event_type, amount from fin_journal where"
                + " event_type in ('CommissionAccrued', 'CommissionReversed') and source_ref like 'COM-%' and"
                + " reverses_ref is null")) {
            journals.merge(String.valueOf(j.get("source_ref")), (BigDecimal) j.get("amount"), BigDecimal::add);
        }
        for (Map<String, Object> c : jdbc.queryForList("select record_ref, amount, line_kind from dist_commission where"
                + " created_at >= ? and created_at < ? order by id", start, end)) {
            String ref = String.valueOf(c.get("record_ref"));
            BigDecimal amount = (BigDecimal) c.get("amount");
            if (amount.signum() >= 0) {
                ledgerAccrued = ledgerAccrued.add(amount);
            } else {
                ledgerReversed = ledgerReversed.add(amount.negate());
            }
            BigDecimal journal = journals.get(ref);
            if (journal == null) {
                breaks.add(Map.of("kind", "NO_JOURNAL", "ref", ref, "ledger", amount, "detail",
                        "Commission line " + ref + " has no subledger journal (unposted or posting failed)"));
            } else {
                if (amount.signum() >= 0) {
                    journalAccrued = journalAccrued.add(journal);
                } else {
                    journalReversed = journalReversed.add(journal);
                }
                if (journal.compareTo(amount.abs()) != 0) {
                    breaks.add(Map.of("kind", "AMOUNT_MISMATCH", "ref", ref, "ledger", amount, "journal", journal,
                            "detail", "Ledger " + amount.toPlainString() + " vs journal " + journal.toPlainString()));
                } else {
                    matched++;
                }
            }
        }
        List<Map<String, Object>> statements = new ArrayList<>();
        for (Map<String, Object> s : jdbc.queryForList("select record_ref, net_amount, batch_ref from dist_statement"
                + " where status = 'PAID' and paid_at >= ? and paid_at < ?", start, end)) {
            String ref = String.valueOf(s.get("record_ref"));
            BigDecimal journal = jdbc.queryForObject("select coalesce(sum(amount), 0) from fin_journal where event_type ="
                    + " 'CommissionPaid' and source_ref = ? and reverses_ref is null", BigDecimal.class, ref);
            boolean ok = journal.compareTo((BigDecimal) s.get("net_amount")) == 0;
            statements.add(Map.of("statementRef", ref, "net", s.get("net_amount"), "journal", journal, "matched", ok));
            if (!ok) {
                breaks.add(Map.of("kind", "PAYMENT_JOURNAL", "ref", ref, "ledger", s.get("net_amount"), "journal",
                        journal, "detail", "Paid statement " + ref + " vs CommissionPaid journals"));
            }
        }
        List<Map<String, Object>> batches = new ArrayList<>();
        for (CommissionPaymentBatch b : em.createQuery("select b from CommissionPaymentBatch b where b.releasedAt >= :s"
                + " and b.releasedAt < :e order by b.id", CommissionPaymentBatch.class).setParameter("s", start)
                .setParameter("e", end).getResultList()) {
            BigDecimal statementsTotal = jdbc.queryForObject("select coalesce(sum(net_amount), 0) from dist_statement"
                    + " where batch_ref = ?", BigDecimal.class, b.getRef());
            BigDecimal bank = b.getSettledAmount();
            boolean ok = bank != null && bank.compareTo(b.getTotalAmount()) == 0
                    && statementsTotal.compareTo(b.getTotalAmount()) == 0;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("batchRef", b.getRef());
            row.put("controlTotal", b.getTotalAmount());
            row.put("statementsTotal", statementsTotal);
            row.put("bankSettled", bank);
            row.put("bankReference", b.getBankReference());
            row.put("provider", b.getProvider());
            row.put("matched", ok);
            batches.add(row);
            if (!ok) {
                breaks.add(Map.of("kind", bank == null ? "NOT_SETTLED" : "BANK_MISMATCH", "ref", b.getRef(), "ledger",
                        b.getTotalAmount(), "detail", bank == null ? "Released but no bank settlement yet"
                                : "Control total, statements and bank settlement disagree"));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("ledgerAccrued", ledgerAccrued);
        out.put("ledgerReversed", ledgerReversed);
        out.put("journalAccrued", journalAccrued);
        out.put("journalReversed", journalReversed);
        out.put("matchedLines", matched);
        out.put("statements", statements);
        out.put("batches", batches);
        out.put("breaks", breaks);
        out.put("reconciled", breaks.isEmpty());
        out.put("bankNote", "The payout bank is simulated (PAYOUT_SIM): its settlement confirms each released batch in"
                + " full. A real bank statement feed replaces it once a payout provider is contracted (D12).");
        return out;
    }

    // ── downline (NS-SH06-006) ───────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<Map<String, Object>> downline(String intermediaryRef) {
        user("READ_DISTRIBUTION");
        return downlineOf(intermediary(intermediaryRef).getRef());
    }

    /** Every intermediary below {@code ref} (to five levels), with its book size and commission totals. */
    public List<Map<String, Object>> downlineOf(String ref) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> level = List.of(ref);
        java.util.Set<String> seen = new java.util.HashSet<>(level);
        for (int depth = 1; depth <= 5 && !level.isEmpty(); depth++) {
            List<String> next = new ArrayList<>();
            for (String parent : level) {
                for (Map<String, Object> child : jdbc.queryForList("select c.record_ref, c.name, c.intermediary_type,"
                        + " c.intermediary_level, c.status from dist_intermediary c join dist_intermediary p on p.id ="
                        + " c.parent_id where p.record_ref = ? order by c.name", parent)) {
                    String childRef = String.valueOf(child.get("record_ref"));
                    if (!seen.add(childRef)) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("ref", childRef);
                    row.put("name", child.get("name"));
                    row.put("type", child.get("intermediary_type"));
                    row.put("level", child.get("intermediary_level"));
                    row.put("status", child.get("status"));
                    row.put("depth", depth);
                    row.put("parentRef", parent);
                    row.put("openPolicies", jdbc.queryForObject("select count(*) from dist_policy_assignment a join"
                            + " dist_intermediary i on i.id = a.intermediary_id where i.record_ref = ? and"
                            + " a.open_policy_ref is not null", Integer.class, childRef));
                    row.put("commissionAccrued", jdbc.queryForObject("select coalesce(sum(c.amount), 0) from"
                            + " dist_commission c join dist_intermediary i on i.id = c.intermediary_id where"
                            + " i.record_ref = ?", BigDecimal.class, childRef));
                    row.put("overrideEarned", jdbc.queryForObject("select coalesce(sum(c.amount), 0) from"
                            + " dist_commission c join dist_intermediary i on i.id = c.intermediary_id where"
                            + " i.record_ref = ? and c.calc_trace like 'Override %' and c.policy_ref in (select"
                            + " a.policy_ref from dist_policy_assignment a join dist_intermediary d on d.id ="
                            + " a.intermediary_id where d.record_ref = ?)", BigDecimal.class, ref, childRef));
                    out.add(row);
                    next.add(childRef);
                }
            }
            level = next;
        }
        return out;
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private Intermediary intermediary(String ref) {
        if (ref == null || ref.isBlank()) {
            throw new IllegalArgumentException("Give the intermediary reference, e.g. INT-00001.");
        }
        return em.createQuery("select i from Intermediary i where i.ref = :ref", Intermediary.class)
                .setParameter("ref", ref.trim().toUpperCase(Locale.ROOT)).getResultStream().findFirst()
                .orElseThrow(() -> new NotFoundException("Intermediary " + ref + " not found"));
    }

    private String nextRef(String prefix, String table) {
        Integer n = jdbc.queryForObject("select count(*) from " + table, Integer.class);
        int next = (n == null ? 0 : n) + 1;
        String ref;
        do {
            ref = String.format("%s%05d", prefix, next++);
        } while (jdbc.queryForObject("select count(*) from " + table + " where record_ref = ?", Integer.class, ref) > 0);
        return ref;
    }

    private AppUser user(String permission) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo(permission);
        return user;
    }

    private static BigDecimal percent(JsonNode body, String field) {
        String raw = text(body, field);
        if (raw == null) {
            throw new IllegalArgumentException(field + " is required.");
        }
        try {
            BigDecimal value = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
            if (value.signum() < 0 || value.compareTo(HUNDRED) > 0) {
                throw new IllegalArgumentException(field + " must be between 0 and 100.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be a percentage.");
        }
    }

    private static int integer(JsonNode body, String field, int fallback, int min, int max) {
        String raw = text(body, field);
        if (raw == null) {
            return fallback;
        }
        try {
            int v = Integer.parseInt(raw);
            if (v < min || v > max) {
                throw new IllegalArgumentException(field + " must be from " + min + " to " + max + ".");
            }
            return v;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be a whole number.");
        }
    }

    static String text(JsonNode body, String field) {
        if (body == null || !body.hasNonNull(field)) {
            return null;
        }
        String v = body.get(field).asText().trim();
        return v.isEmpty() ? null : v;
    }

    private static LocalDate date(String raw, LocalDate fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return LocalDate.parse(raw.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("Dates look like 2026-12-31.");
        }
    }

    private static LocalDate toDate(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Date d) {
            return d.toLocalDate();
        }
        if (value instanceof LocalDate d) {
            return d;
        }
        if (value instanceof java.sql.Timestamp t) {
            return t.toLocalDateTime().toLocalDate();
        }
        return LocalDate.parse(value.toString().substring(0, 10));
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    static Map<String, Object> camel(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        row.forEach((k, v) -> {
            if ("content".equalsIgnoreCase(k)) {
                return;
            }
            StringBuilder name = new StringBuilder();
            boolean up = false;
            for (char ch : k.toLowerCase(Locale.ROOT).toCharArray()) {
                if (ch == '_') {
                    up = true;
                } else {
                    name.append(up ? Character.toUpperCase(ch) : ch);
                    up = false;
                }
            }
            Object value = v instanceof java.sql.Timestamp ts ? ts.toLocalDateTime().toString()
                    : v instanceof java.sql.Date d ? d.toLocalDate().toString() : v;
            out.put(name.toString(), value);
        });
        return out;
    }
}
