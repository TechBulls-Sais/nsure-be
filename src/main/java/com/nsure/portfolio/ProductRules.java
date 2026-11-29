package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The typed rules a product configuration may carry (NS-SH02-001, NS-SH02-005). Every rule has a schema — type, unit,
 * range or allowed values — and an owner (the function that signs it off). Rules are values only: an unknown key, a
 * value of the wrong type or out of range, a broken dependency or a prohibited combination is refused, and nothing a
 * business user enters is ever executed. The release checklist (AT-SH02-01) requires the refund and termination rules.
 *
 * <p>The ranges and prohibited combinations are DEMO DEFAULTS standing in for decisions D02, D03 and D05.
 */
public final class ProductRules {

    /** One rule's schema. {@code type}: INT, MONEY, ENUM or LIST. */
    public record RuleDef(String key, String label, String type, String unit, Integer min, Integer max,
            List<String> allowed, String owner, String releaseGroup, String help, Map<String, List<String>> itemSchema) {

        public RuleDef(String key, String label, String type, String unit, Integer min, Integer max,
                List<String> allowed, String owner, String releaseGroup, String help) {
            this(key, label, type, unit, min, max, allowed, owner, releaseGroup, help, null);
        }
    }

    // ── NS-SH02-001: typed benefit definitions (not free text) ──────────────────────────────────────
    public static final List<String> BENEFIT_CODES = List.of("DEATH", "ACCIDENTAL_DEATH", "FUNERAL",
            "CRITICAL_ILLNESS", "DISABILITY", "INCOME_PROTECTION", "HOSPITAL_CASH", "CASHBACK", "RETURN_OF_PREMIUM");
    public static final List<String> BENEFIT_EVENTS = List.of("DEATH", "ACCIDENTAL_DEATH", "CI_DIAGNOSIS",
            "PERMANENT_DISABILITY", "TEMPORARY_DISABILITY", "HOSPITALISATION", "SURVIVAL");
    public static final List<String> BENEFIT_BASES = List.of("SUM_ASSURED_PERCENT", "FIXED", "DAILY_BENEFIT");
    /** Which insured event pays which benefit (a benefit paid on any other event is refused). */
    static final Map<String, List<String>> BENEFIT_EVENT = Map.of(
            "DEATH", List.of("DEATH"),
            "ACCIDENTAL_DEATH", List.of("ACCIDENTAL_DEATH"),
            "FUNERAL", List.of("DEATH", "ACCIDENTAL_DEATH"),
            "CRITICAL_ILLNESS", List.of("CI_DIAGNOSIS"),
            "DISABILITY", List.of("PERMANENT_DISABILITY"),
            "INCOME_PROTECTION", List.of("TEMPORARY_DISABILITY", "PERMANENT_DISABILITY"),
            "HOSPITAL_CASH", List.of("HOSPITALISATION"),
            "CASHBACK", List.of("SURVIVAL"),
            "RETURN_OF_PREMIUM", List.of("SURVIVAL"));

    public static final List<RuleDef> CATALOG = List.of(
            new RuleDef("ageBasis", "Age basis", "ENUM", null, null, null,
                    List.of("LAST_BIRTHDAY", "NEAREST_BIRTHDAY", "NEXT_BIRTHDAY"), "Actuarial", "Calculation",
                    "How a life's age is counted for entry ages and rates."),
            new RuleDef("termYears", "Policy term", "INT", "years", 0, 50, null, "Actuarial", null,
                    "0 means whole of life."),
            new RuleDef("cessationAge", "Cover ceases at age", "INT", "years", 50, 100, null, "Underwriting",
                    "Termination", "Cover ends at this age even within the term."),
            new RuleDef("lapseAfterMissedPremiums", "Lapse after missed premiums", "INT", "premiums", 1, 6, null,
                    "Operations", "Termination", "Unpaid premiums, after grace, before the policy lapses."),
            new RuleDef("reinstatementMonths", "Reinstatement window", "INT", "months", 0, 36, null, "Operations", null,
                    "How long after lapse a policy may be reinstated."),
            new RuleDef("reinstatementEvidence", "Reinstatement evidence", "ENUM", null, null, null,
                    List.of("NONE", "HEALTH_DECLARATION", "FULL_UNDERWRITING"), "Underwriting", null,
                    "What a reinstatement needs."),
            new RuleDef("coolingOffDays", "Cooling-off period", "INT", "days", 0, 60, null, "Compliance", "Refund",
                    "Days after issue in which the customer may cancel."),
            new RuleDef("refundOnCancellation", "Refund on cancellation", "ENUM", null, null, null,
                    List.of("NO_REFUND", "FULL_WITHIN_COOLING_OFF", "PRO_RATA_UNEARNED"), "Finance", "Refund",
                    "What is refunded when the policy is cancelled."),
            new RuleDef("maxCoverWithoutEvidence", "Cover without medical evidence", "MONEY", "BWP", 0, 10_000_000,
                    null, "Underwriting", null, "Above this, cover needs manual underwriting."),
            new RuleDef("maxBeneficiaries", "Most beneficiaries", "INT", "people", 1, 20, null, "Legal", null,
                    "How many beneficiaries a policy may name."),
            new RuleDef("riders", "Riders", "LIST", null, null, null,
                    List.of("ACCIDENTAL_DEATH", "WAIVER_OF_PREMIUM", "CASHBACK", "RETURN_OF_PREMIUM", "ADDITIONAL_LIFE"),
                    "Product", null, "Optional benefits sold with the plan."),
            new RuleDef("survivalBenefitElection", "Survival benefit election", "ENUM", null, null, null,
                    List.of("ONE_OF", "ANY"), "Product", null,
                    "ONE_OF: a policy elects at most one of cashback and return of premium (PACK-TERM)."),
            new RuleDef("claimEvidence", "Claim evidence", "LIST", null, null, null,
                    List.of("DEATH_CERTIFICATE", "ID_DOCUMENT", "MEDICAL_REPORT", "HOSPITAL_INVOICE", "POLICE_REPORT"),
                    "Claims", null, "Documents a claim on this product needs."),
            new RuleDef("benefits", "Benefit definitions", "BENEFITS", null, 0, 10_000_000, BENEFIT_CODES, "Product",
                    "Benefits", "Each benefit: code, the insured event that pays it, the amount basis (percent of sum"
                            + " assured, fixed or daily benefit), its value and waiting period.",
                    Map.of("code", BENEFIT_CODES, "event", BENEFIT_EVENTS, "basis", BENEFIT_BASES)),
            new RuleDef("claimCalculation", "Claim calculation", "ENUM", null, null, null,
                    List.of("SUM_ASSURED_LESS_ARREARS", "SUM_ASSURED"), "Claims", "Claims",
                    "How a claim's benefit is worked out: the sum assured less outstanding premium, or in full."),
            new RuleDef("billingTiming", "Billing timing", "ENUM", null, null, null,
                    List.of("IN_ADVANCE", "IN_ARREARS"), "Finance", "Billing",
                    "Whether premium is billed before or after the period it pays for."),
            new RuleDef("billingDay", "Billing day", "INT", "day of month", 1, 28, null, "Finance", null,
                    "The day of the month instalments fall due."),
            new RuleDef("prorationBasis", "Proration basis", "ENUM", null, null, null,
                    List.of("DAILY", "NONE"), "Finance", "Billing",
                    "How a mid-period change is charged or refunded."));

    /**
     * NS-SH02-002: the versioned calculation formulas the rules call for. Pinned in the release manifest; a rule
     * value without a formula in this service version is a compatibility failure, not a silent default.
     */
    static Map<String, String> formulasFor(JsonNode rules) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("age", rules.hasNonNull("ageBasis") ? "age-basis/1" : null);
        out.put("premiumCharges", "premium-charges/1");
        String claim = text(rules, "claimCalculation");
        out.put("claim", claim == null ? null : "SUM_ASSURED_LESS_ARREARS".equals(claim) ? "claim-benefit/1"
                : "claim-benefit-full/1");
        String refund = text(rules, "refundOnCancellation");
        out.put("refund", refund == null || "NO_REFUND".equals(refund) ? null
                : "PRO_RATA_UNEARNED".equals(refund) ? "refund-pro-rata/1" : "refund-cooling-off/1");
        String proration = text(rules, "prorationBasis");
        out.put("proration", proration == null || "NONE".equals(proration) ? null : "proration-daily/1");
        boolean hospital = false;
        for (JsonNode b : rules.path("benefits")) {
            hospital |= "HOSPITAL_CASH".equals(b.path("code").asText());
        }
        out.put("hospitalCash", hospital ? "carecash-benefit/1" : null);
        out.values().removeIf(java.util.Objects::isNull);
        return out;
    }

    private static final Map<String, RuleDef> BY_KEY = new LinkedHashMap<>();

    static {
        CATALOG.forEach(def -> BY_KEY.put(def.key(), def));
    }

    private ProductRules() {
    }

    /** Parses stored rules; blank is an empty set. */
    static ObjectNode parse(ObjectMapper mapper, String json) {
        if (json == null || json.isBlank()) {
            return mapper.createObjectNode();
        }
        try {
            JsonNode node = mapper.readTree(json);
            return node instanceof ObjectNode object ? object : mapper.createObjectNode();
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            return mapper.createObjectNode();
        }
    }

    /**
     * Cleans the rules a request sends: unknown keys and malformed values are refused with every problem at once.
     * Null or empty values are dropped (the rule is simply not set).
     */
    static ObjectNode clean(ObjectMapper mapper, JsonNode rules) {
        ObjectNode out = mapper.createObjectNode();
        if (rules == null || rules.isNull()) {
            return out;
        }
        if (!rules.isObject()) {
            throw new IllegalArgumentException("rules must be an object of rule values.");
        }
        List<String> errors = new ArrayList<>();
        Iterator<Map.Entry<String, JsonNode>> fields = rules.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            RuleDef def = BY_KEY.get(field.getKey());
            JsonNode value = field.getValue();
            if (def == null) {
                errors.add("'" + field.getKey() + "' is not a product rule. Rules are values from the rule catalogue;"
                        + " nothing entered here is executed.");
                continue;
            }
            if (value == null || value.isNull() || (value.isTextual() && value.asText().isBlank())
                    || (value.isArray() && value.isEmpty())) {
                continue;
            }
            switch (def.type()) {
                case "INT", "MONEY" -> {
                    if (!value.canConvertToLong() && !(value.isTextual() && value.asText().trim().matches("-?\\d+"))) {
                        errors.add(def.label() + " must be a whole number" + unit(def) + ".");
                        continue;
                    }
                    long n = value.isTextual() ? Long.parseLong(value.asText().trim()) : value.asLong();
                    if ((def.min() != null && n < def.min()) || (def.max() != null && n > def.max())) {
                        errors.add(def.label() + " must be between " + def.min() + " and " + def.max() + unit(def) + ".");
                        continue;
                    }
                    out.put(def.key(), n);
                }
                case "ENUM" -> {
                    String v = value.asText().trim();
                    if (!def.allowed().contains(v)) {
                        errors.add(def.label() + " must be one of " + String.join(", ", def.allowed()) + ".");
                        continue;
                    }
                    out.put(def.key(), v);
                }
                case "LIST" -> {
                    if (!value.isArray()) {
                        errors.add(def.label() + " must be a list.");
                        continue;
                    }
                    ArrayNode list = out.putArray(def.key());
                    for (JsonNode item : value) {
                        String v = item.asText().trim();
                        if (!def.allowed().contains(v)) {
                            errors.add(def.label() + ": '" + v + "' is not one of " + String.join(", ", def.allowed()) + ".");
                        } else {
                            list.add(v);
                        }
                    }
                }
                case "BENEFITS" -> {
                    if (!value.isArray()) {
                        errors.add(def.label() + " must be a list of benefits.");
                        continue;
                    }
                    ArrayNode list = out.putArray(def.key());
                    Set<String> seen = new java.util.HashSet<>();
                    int n = 0;
                    for (JsonNode item : value) {
                        n++;
                        String code = item.path("code").asText("").trim();
                        String event = item.path("event").asText("").trim();
                        String basis = item.path("basis").asText("").trim();
                        String where = "Benefit " + n + (code.isEmpty() ? "" : " (" + code + ")");
                        if (!BENEFIT_CODES.contains(code)) {
                            errors.add(where + ": code must be one of " + String.join(", ", BENEFIT_CODES) + ".");
                            continue;
                        }
                        if (!seen.add(code)) {
                            errors.add(where + ": defined twice.");
                            continue;
                        }
                        if (!BENEFIT_EVENT.get(code).contains(event)) {
                            errors.add(where + ": paid on " + String.join(" or ", BENEFIT_EVENT.get(code))
                                    + ", not '" + event + "'.");
                            continue;
                        }
                        if (!BENEFIT_BASES.contains(basis)) {
                            errors.add(where + ": basis must be one of " + String.join(", ", BENEFIT_BASES) + ".");
                            continue;
                        }
                        if ("HOSPITAL_CASH".equals(code) != "DAILY_BENEFIT".equals(basis)) {
                            errors.add(where + ": only hospital cash is paid as a daily benefit, and it always is.");
                            continue;
                        }
                        String raw = item.path("value").asText("").trim();
                        if (!raw.matches("\\d{1,8}")) {
                            errors.add(where + ": value must be a whole number.");
                            continue;
                        }
                        long amount = Long.parseLong(raw);
                        if ("SUM_ASSURED_PERCENT".equals(basis) && (amount < 1 || amount > 200)) {
                            errors.add(where + ": a percentage of the sum assured is 1 to 200.");
                            continue;
                        }
                        if (amount < 1 || amount > def.max()) {
                            errors.add(where + ": value must be between 1 and " + def.max() + ".");
                            continue;
                        }
                        String waitingRaw = item.path("waitingMonths").asText("0").trim();
                        int waiting = waitingRaw.matches("\\d{1,2}") ? Integer.parseInt(waitingRaw) : -1;
                        if (waiting < 0 || waiting > 36) {
                            errors.add(where + ": waiting period is 0 to 36 months.");
                            continue;
                        }
                        ObjectNode clean = list.addObject();
                        clean.put("code", code);
                        clean.put("event", event);
                        clean.put("basis", basis);
                        clean.put("value", amount);
                        clean.put("waitingMonths", waiting);
                    }
                }
                default -> errors.add(def.label() + " has an unknown type.");
            }
        }
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", errors));
        }
        return out;
    }

    /**
     * Dependencies and prohibited combinations across the rules and the configuration's own settings (NS-SH02-005).
     * Empty when the combination is allowed.
     */
    static List<String> conflicts(ObjectNode rules, ProductConfiguration row) {
        List<String> problems = new ArrayList<>();
        if (row.getMinAge() < 0 || row.getMaxAge() > 100 || row.getMinAge() > row.getMaxAge()) {
            problems.add("Entry ages must be between 0 and 100, the minimum no higher than the maximum.");
        }
        if (row.getCoverAmount() <= 0 || row.getPremiumAmount() <= 0) {
            problems.add("Cover and premium must be greater than zero.");
        }
        if (row.getWaitingMonths() < 0 || row.getWaitingMonths() > 36) {
            problems.add("The waiting period must be 0 to 36 months.");
        }
        if (row.getGraceDays() < 0 || row.getGraceDays() > 90) {
            problems.add("The grace period must be 0 to 90 days.");
        }
        if (!Set.of("Monthly", "Quarterly", "Annually").contains(row.getFrequency())) {
            problems.add("Premium frequency must be Monthly, Quarterly or Annually.");
        }
        Integer cessation = intRule(rules, "cessationAge");
        Integer term = intRule(rules, "termYears");
        if (cessation != null && cessation <= row.getMaxAge()) {
            problems.add("Cover ceases at " + cessation + ", which is not after the oldest entry age (" + row.getMaxAge()
                    + "): someone entering at that age would have no cover.");
        }
        if (cessation != null && term != null && term > 0 && row.getMinAge() + term > cessation + 30) {
            problems.add("A " + term + "-year term from the youngest entry age runs far past cessation at " + cessation
                    + "; shorten the term or raise the cessation age.");
        }
        List<String> riders = list(rules, "riders");
        if (riders.contains("RETURN_OF_PREMIUM") && (term == null || term == 0)) {
            problems.add("Return of premium needs a survival date: set a policy term (whole of life has none, D05).");
        }
        if (riders.contains("RETURN_OF_PREMIUM") && riders.contains("CASHBACK")
                && !"ONE_OF".equals(text(rules, "survivalBenefitElection"))) {
            // PACK-TERM: both may be offered, as alternatives a policy elects one of; never both on one policy.
            problems.add("Cashback and return of premium together on one policy are not an approved combination (demo"
                    + " rule, D05): offer them as alternatives (survival benefit election ONE_OF).");
        }
        if ("FULL_WITHIN_COOLING_OFF".equals(text(rules, "refundOnCancellation"))
                && (intRule(rules, "coolingOffDays") == null || intRule(rules, "coolingOffDays") == 0)) {
            problems.add("A full refund within cooling-off needs a cooling-off period of at least one day.");
        }
        Integer evidenceLimit = intRule(rules, "maxCoverWithoutEvidence");
        if (evidenceLimit != null && !"Manual review".equals(row.getUnderwriting())
                && row.getCoverAmount() > evidenceLimit) {
            problems.add(row.getUnderwriting() + " cannot accept cover of " + row.getCoverAmount() + " above the "
                    + evidenceLimit + " evidence limit: choose manual review or lower the cover.");
        }
        List<String> benefitCodes = new ArrayList<>();
        rules.path("benefits").forEach(b -> benefitCodes.add(b.path("code").asText()));
        if (benefitCodes.contains("RETURN_OF_PREMIUM") && (term == null || term == 0)) {
            problems.add("A return of premium benefit needs a survival date: set a policy term.");
        }
        if (benefitCodes.contains("CASHBACK") && benefitCodes.contains("RETURN_OF_PREMIUM")) {
            problems.add("Cashback and return of premium together are not an approved combination (demo rule, D05).");
        }
        if ("PRO_RATA_UNEARNED".equals(text(rules, "refundOnCancellation"))
                && "NONE".equals(text(rules, "prorationBasis"))) {
            problems.add("A pro-rata refund needs a proration basis other than NONE.");
        }
        Integer reinstatement = intRule(rules, "reinstatementMonths");
        if (reinstatement != null && reinstatement > 6 && "NONE".equals(text(rules, "reinstatementEvidence"))) {
            problems.add("Reinstating more than 6 months after lapse needs at least a health declaration.");
        }
        if (row.getBenefits() != null && row.getBenefits().contains("Hospital cash")
                && riders.contains("RETURN_OF_PREMIUM")) {
            problems.add("Hospital cash plans do not carry a return of premium rider (demo rule).");
        }
        return problems;
    }

    /** Release rules that are not set: the refund and termination rules every product must have (AT-SH02-01). */
    static List<String> missingForRelease(ObjectNode rules, String group) {
        List<String> missing = new ArrayList<>();
        for (RuleDef def : CATALOG) {
            if (group.equals(def.releaseGroup()) && !rules.hasNonNull(def.key())) {
                missing.add(def.label() + " (" + def.owner() + ")");
            }
        }
        return missing;
    }

    /** A life's age on {@code on} under the configured age basis (last birthday when none is set). */
    public static int age(String basis, LocalDate dateOfBirth, LocalDate on) {
        int last = Period.between(dateOfBirth, on).getYears();
        if ("NEXT_BIRTHDAY".equals(basis)) {
            return last + 1;
        }
        if ("NEAREST_BIRTHDAY".equals(basis)) {
            LocalDate lastBirthday = dateOfBirth.plusYears(last);
            return lastBirthday.plusMonths(6).isAfter(on) ? last : last + 1;
        }
        return last;
    }

    static Integer intRule(JsonNode rules, String key) {
        return rules.hasNonNull(key) && rules.get(key).canConvertToInt() ? rules.get(key).asInt() : null;
    }

    static String text(JsonNode rules, String key) {
        return rules.hasNonNull(key) ? rules.get(key).asText() : null;
    }

    static List<String> list(JsonNode rules, String key) {
        List<String> out = new ArrayList<>();
        if (rules.has(key) && rules.get(key).isArray()) {
            rules.get(key).forEach(item -> out.add(item.asText()));
        }
        return out;
    }

    private static String unit(RuleDef def) {
        return def.unit() == null ? "" : " " + def.unit();
    }
}
