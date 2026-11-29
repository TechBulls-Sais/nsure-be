package com.nsure.calculation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * The versioned calculation formulas (NS-SH03-002, NS-SH03-005, NS-SH03-006). Each formula is pure: the same inputs
 * under the same id and version always give the same result, with every intermediate step and its rounding recorded.
 * A changed formula is a new version (the old one stays here so earlier traces still replay); the approved golden
 * vectors ({@code calculation/golden-vectors.json}) fail the build and the deployment if a formula drifts from its
 * baseline. Release manifests pin the formula versions a product uses (NS-SH02-002).
 *
 * <p>Money is BigDecimal throughout, rounded half-up to the cent at the step that says so; never binary floating point.
 */
public final class CalculationFormulas {

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    /** One intermediate step: what was done, its value and the rounding applied to it (null when exact). */
    public record Step(String label, String value, String rounding) {
    }

    /** A formula's answer: the result, each step and the rounding rule of the final figure. */
    public record Result(String result, List<Step> steps, String rounding) {

        public BigDecimal amount() {
            return new BigDecimal(result);
        }

        ArrayNode stepsJson() {
            ArrayNode out = MAPPER.createArrayNode();
            steps.forEach(s -> out.addObject().put("label", s.label()).put("value", s.value())
                    .put("rounding", s.rounding()));
            return out;
        }
    }

    /** A formula's identity, version, what it needs and what it does. */
    public record Formula(String id, int version, String description, List<String> inputs,
            Function<JsonNode, Result> body) {

        public String key() {
            return id + "/" + version;
        }

        /** A fingerprint of the formula's definition, pinned in release manifests. */
        public String fingerprint() {
            return sha256(key() + "|" + description + "|" + String.join(",", inputs));
        }
    }

    private static final Map<String, Formula> REGISTRY = new LinkedHashMap<>();

    static {
        register(new Formula("age-basis", 1, "Age on a date under an age basis: last, nearest or next birthday. A"
                + " 29 February birthday is reached on 1 March in a common year.", List.of("dateOfBirth", "on", "basis"),
                CalculationFormulas::age));
        register(new Formula("premium-charges", 1, "Risk premium, then discounts (percent of the running premium),"
                + " then fees (fixed or percent), then taxes (percent of premium after discounts and fees); each step"
                + " rounded half-up to the cent.", List.of("riskPremium", "charges[code,kind,method,value]"),
                CalculationFormulas::charges));
        register(new Formula("proration-daily", 1, "Change in monthly premium × days left in the current premium"
                + " period / days in the period (half-up to the cent), plus the change for each whole month a backdated"
                + " change reaches back.", List.of("monthlyChange", "periodEnd", "effective"),
                CalculationFormulas::proration));
        register(new Formula("refund-pro-rata", 1, "Premium paid for a cover period × unused days / days in the"
                + " period (actual days, leap years included), half-up to the cent.",
                List.of("premiumPaid", "coverFrom", "coverTo", "cancelledOn"), CalculationFormulas::refundProRata));
        register(new Formula("refund-cooling-off", 1, "Every premium collected and not reversed is refunded in full.",
                List.of("premiums[]"), CalculationFormulas::refundCoolingOff));
        register(new Formula("claim-benefit", 1, "Sum assured on the event date less outstanding premium (never below"
                + " zero, half-up to the cent), capped at what is left of the life and policy benefit limits; the"
                + " approved payout may be lower (partial) but never higher.",
                List.of("sumAssured", "deductions", "limitRemaining"), CalculationFormulas::claimBenefit));
        register(new Formula("carecash-benefit", 1, "Care Cash benefit: ward days × daily benefit, ICU days × ICU"
                + " percent of the daily benefit, day-case and surgical percentages, long-stay and maternity multiples"
                + " of the daily benefit and any fixed amount (accidental death), after eligibility, waiting periods and"
                + " day limits; a day case rounds its own and its surgical part to the cent, an admission rounds the total;"
                + " half-up.", List.of("dailyBenefit", "wardDays", "icuDays", "icuPercent",
                        "dayCasePercent", "surgeryPercent", "dailyMultiples", "fixedAmount"),
                CalculationFormulas::careCash));
    }

    private CalculationFormulas() {
    }

    private static void register(Formula formula) {
        REGISTRY.put(formula.key(), formula);
    }

    public static List<Formula> all() {
        return new ArrayList<>(REGISTRY.values());
    }

    public static boolean supports(String key) {
        return REGISTRY.containsKey(key);
    }

    public static Formula formula(String key) {
        Formula formula = REGISTRY.get(key);
        if (formula == null) {
            throw new IllegalArgumentException("Formula " + key + " is not supported by this service version.");
        }
        return formula;
    }

    /** Runs {@code key} (id/version) on {@code inputs}. */
    public static Result run(String key, JsonNode inputs) {
        return formula(key).body().apply(inputs);
    }

    // ── formulas ─────────────────────────────────────────────────────────────────────────────────

    static Result age(JsonNode in) {
        LocalDate born = LocalDate.parse(text(in, "dateOfBirth"));
        LocalDate on = LocalDate.parse(text(in, "on"));
        String basis = text(in, "basis").toUpperCase(Locale.ROOT);
        List<Step> steps = new ArrayList<>();
        int last = java.time.Period.between(born, on).getYears();
        steps.add(new Step("Completed years from " + born + " to " + on, String.valueOf(last), null));
        int age = switch (basis) {
            case "NEXT_BIRTHDAY" -> last + 1;
            case "NEAREST_BIRTHDAY" -> born.plusYears(last).plusMonths(6).isAfter(on) ? last : last + 1;
            case "LAST_BIRTHDAY" -> last;
            default -> throw new IllegalArgumentException("Unknown age basis " + basis + ": no basis is assumed.");
        };
        steps.add(new Step("Age " + basis.toLowerCase(Locale.ROOT).replace('_', ' '), String.valueOf(age), null));
        return new Result(String.valueOf(age), steps, "Whole years");
    }

    static Result charges(JsonNode in) {
        BigDecimal premium = money(in, "riskPremium");
        List<Step> steps = new ArrayList<>();
        steps.add(new Step("Risk premium", premium.toPlainString(), null));
        BigDecimal running = premium;
        for (String kind : List.of("DISCOUNT", "FEE", "TAX")) {
            for (JsonNode c : in.path("charges")) {
                if (!kind.equals(c.path("kind").asText())) {
                    continue;
                }
                String method = c.path("method").asText("PERCENT");
                BigDecimal value = new BigDecimal(c.path("value").asText("0"));
                BigDecimal effect = "FIXED".equals(method) ? value.setScale(2, RoundingMode.HALF_UP)
                        : running.multiply(value).divide(HUNDRED, 2, RoundingMode.HALF_UP);
                if ("DISCOUNT".equals(kind)) {
                    effect = effect.negate();
                }
                running = running.add(effect);
                steps.add(new Step(kind.charAt(0) + kind.substring(1).toLowerCase(Locale.ROOT) + " "
                        + c.path("code").asText() + " (" + ("FIXED".equals(method) ? "fixed " + value.toPlainString()
                        : value.toPlainString() + "%") + ")", effect.toPlainString(),
                        "FIXED".equals(method) ? null : "half-up to the cent"));
            }
        }
        running = running.max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        steps.add(new Step("Premium payable", running.toPlainString(), "half-up to the cent"));
        return new Result(running.toPlainString(), steps, "Each step half-up to the cent");
    }

    static Result proration(JsonNode in) {
        BigDecimal change = money(in, "monthlyChange");
        LocalDate periodEnd = LocalDate.parse(text(in, "periodEnd"));
        LocalDate effective = LocalDate.parse(text(in, "effective"));
        LocalDate periodStart = periodEnd.minusMonths(1);
        List<Step> steps = new ArrayList<>();
        if (change.signum() == 0) {
            steps.add(new Step("No change in premium", "0.00", null));
            return new Result("0.00", steps, "half-up to the cent");
        }
        LocalDate from = effective.isBefore(periodStart) ? periodStart : effective;
        if (!from.isBefore(periodEnd)) {
            steps.add(new Step("Effective on or after the period end " + periodEnd + ": nothing for this period",
                    "0.00", null));
            return new Result("0.00", steps, "half-up to the cent");
        }
        long days = ChronoUnit.DAYS.between(periodStart, periodEnd);
        long remaining = ChronoUnit.DAYS.between(from, periodEnd);
        long wholeMonths = effective.isBefore(periodStart) ? ChronoUnit.MONTHS.between(effective, periodStart) : 0;
        steps.add(new Step("Premium period " + periodStart + " to " + periodEnd, days + " days", null));
        steps.add(new Step("Days left from " + from, String.valueOf(remaining), null));
        BigDecimal part = change.multiply(BigDecimal.valueOf(remaining)).divide(BigDecimal.valueOf(days), 2,
                RoundingMode.HALF_UP);
        steps.add(new Step(change.toPlainString() + " × " + remaining + " / " + days, part.toPlainString(),
                "half-up to the cent"));
        BigDecimal back = change.multiply(BigDecimal.valueOf(wholeMonths));
        if (wholeMonths > 0) {
            steps.add(new Step("Backdated: " + wholeMonths + " whole month(s) × " + change.toPlainString(),
                    back.toPlainString(), null));
        }
        BigDecimal total = part.add(back);
        steps.add(new Step("Adjustment", total.toPlainString(), null));
        return new Result(total.toPlainString(), steps, "Period part half-up to the cent; whole months exact");
    }

    static Result refundProRata(JsonNode in) {
        BigDecimal paid = money(in, "premiumPaid");
        LocalDate from = LocalDate.parse(text(in, "coverFrom"));
        LocalDate to = LocalDate.parse(text(in, "coverTo"));
        LocalDate cancelled = LocalDate.parse(text(in, "cancelledOn"));
        if (!to.isAfter(from)) {
            throw new IllegalArgumentException("coverTo must be after coverFrom.");
        }
        List<Step> steps = new ArrayList<>();
        long days = ChronoUnit.DAYS.between(from, to);
        LocalDate clamp = cancelled.isBefore(from) ? from : cancelled.isAfter(to) ? to : cancelled;
        long unused = ChronoUnit.DAYS.between(clamp, to);
        steps.add(new Step("Cover period " + from + " to " + to + " (actual days)", String.valueOf(days), null));
        steps.add(new Step("Unused days from " + clamp, String.valueOf(unused), null));
        BigDecimal refund = paid.multiply(BigDecimal.valueOf(unused)).divide(BigDecimal.valueOf(days), 2,
                RoundingMode.HALF_UP);
        steps.add(new Step(paid.toPlainString() + " × " + unused + " / " + days, refund.toPlainString(),
                "half-up to the cent"));
        return new Result(refund.toPlainString(), steps, "half-up to the cent");
    }

    static Result refundCoolingOff(JsonNode in) {
        List<Step> steps = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int n = 0;
        for (JsonNode p : in.path("premiums")) {
            BigDecimal amount = new BigDecimal(p.asText()).setScale(2, RoundingMode.HALF_UP);
            total = total.add(amount);
            steps.add(new Step("Premium " + (++n), amount.toPlainString(), null));
        }
        steps.add(new Step("Refund of every premium collected", total.toPlainString(), null));
        return new Result(total.setScale(2, RoundingMode.HALF_UP).toPlainString(), steps, "Exact sum of cents");
    }

    static Result claimBenefit(JsonNode in) {
        BigDecimal sumAssured = money(in, "sumAssured");
        BigDecimal deductions = money(in, "deductions");
        BigDecimal remaining = money(in, "limitRemaining");
        List<Step> steps = new ArrayList<>();
        steps.add(new Step("Sum assured on the event date", sumAssured.toPlainString(), null));
        steps.add(new Step("Outstanding premium deducted", deductions.negate().toPlainString(), null));
        BigDecimal eligible = sumAssured.subtract(deductions).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        steps.add(new Step("Eligible amount", eligible.toPlainString(), "half-up to the cent"));
        BigDecimal most = eligible.min(remaining.max(BigDecimal.ZERO));
        if (most.compareTo(eligible) < 0) {
            steps.add(new Step("Capped by the remaining benefit limit " + remaining.toPlainString(),
                    most.toPlainString(), null));
        }
        steps.add(new Step("Most payable", most.toPlainString(), null));
        return new Result(most.toPlainString(), steps, "half-up to the cent");
    }

    static Result careCash(JsonNode in) {
        BigDecimal daily = money(in, "dailyBenefit");
        List<Step> steps = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        int ward = in.path("wardDays").asInt(0);
        if (ward > 0) {
            BigDecimal v = daily.multiply(BigDecimal.valueOf(ward));
            total = total.add(v);
            steps.add(new Step(ward + " ward day(s) × " + daily.toPlainString(), v.toPlainString(), null));
        }
        int icu = in.path("icuDays").asInt(0);
        if (icu > 0) {
            BigDecimal v = daily.multiply(BigDecimal.valueOf(in.path("icuPercent").asInt(0))).divide(HUNDRED)
                    .multiply(BigDecimal.valueOf(icu));
            total = total.add(v);
            steps.add(new Step(icu + " ICU day(s) × " + in.path("icuPercent").asInt(0) + "%", v.toPlainString(), null));
        }
        // A day case rounds its own part and its surgical part to the cent separately; an admission rounds the total.
        boolean dayCase = in.path("dayCasePercent").asInt(0) > 0;
        for (String part : List.of("dayCasePercent", "surgeryPercent")) {
            int pct = in.path(part).asInt(0);
            if (pct > 0) {
                BigDecimal v = daily.multiply(BigDecimal.valueOf(pct)).divide(HUNDRED);
                v = dayCase ? v.setScale(2, RoundingMode.HALF_UP) : v;
                total = total.add(v);
                steps.add(new Step(("dayCasePercent".equals(part) ? "Day case " : "Surgical benefit ") + pct + "%",
                        v.toPlainString(), null));
            }
        }
        int multiples = in.path("dailyMultiples").asInt(0);
        if (multiples > 0) {
            BigDecimal v = daily.multiply(BigDecimal.valueOf(multiples));
            total = total.add(v);
            steps.add(new Step(multiples + " × daily benefit (long stay / maternity)", v.toPlainString(), null));
        }
        BigDecimal fixed = in.hasNonNull("fixedAmount") ? new BigDecimal(in.get("fixedAmount").asText()) : BigDecimal.ZERO;
        if (fixed.signum() > 0) {
            total = total.add(fixed);
            steps.add(new Step("Fixed benefit", fixed.toPlainString(), null));
        }
        total = total.setScale(2, RoundingMode.HALF_UP);
        steps.add(new Step("Benefit", total.toPlainString(), "half-up to the cent"));
        return new Result(total.toPlainString(), steps, "half-up to the cent");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private static String text(JsonNode in, String field) {
        if (in == null || !in.hasNonNull(field) || in.get(field).asText().isBlank()) {
            throw new IllegalArgumentException(field + " is required: no input is assumed.");
        }
        return in.get(field).asText().trim();
    }

    private static BigDecimal money(JsonNode in, String field) {
        try {
            return new BigDecimal(text(in, field));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be an amount.");
        }
    }

    /** Canonical JSON (keys sorted) of the inputs, the basis of the input hash. */
    public static String canonical(JsonNode node) {
        try {
            Object tree = MAPPER.treeToValue(node, Object.class);
            return MAPPER.copy().configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,
                    true).writeValueAsString(tree);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static ObjectNode object() {
        return MAPPER.createObjectNode();
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
