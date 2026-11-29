package com.nsure.portfolio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.nsure.common.Money;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Per-policy product options and the product-level pricing factors around a plan's rated premium (section 06 packs,
 * PACK-TERM, PACK-FUN, CC-CASH, RFP-ENDOW):
 * <ul>
 * <li><b>Options</b> ({@code prod_option}): optional benefits elected at quote or application and priced with it —
 * Term Life cashback or return of premium (alternatives: one survival benefit per policy), Funeral additional life
 * cover (10,000 to 250,000, rated per 1,000 by age), Care Cash cashback. An election is stored on the policy
 * ({@code pol_option_election}) when it is issued, and benefit runs pay an optional benefit only where it was
 * elected.</li>
 * <li><b>Term factors</b> ({@code prod_term_factor}): the selected policy term as a rating factor (Endowment), with
 * the latest age the term may run to.</li>
 * <li><b>Claim features</b> ({@code prod_claim_feature}): the funeral maximum cover per life, and the accident uplift
 * (double accidental benefit) with its own (immediate) waiting period.</li>
 * </ul>
 * Every value is seeded data (demo defaults standing in for decisions D02/D05), never an engineering constant.
 */
@Service
public class ProductOptions {

    public static final String KIND_BENEFIT = "BENEFIT";
    public static final String KIND_COVER = "COVER";
    static final String PERCENT_OF_PLAN = "PERCENT_OF_PLAN";
    static final String RATE_PER_MILLE = "RATE_PER_MILLE";
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);
    /** Claim types that are a death of the life claimed for (additional life cover pays on these). */
    private static final Set<String> DEATH_CLAIMS = Set.of("death benefit", "funeral benefit", "accidental death");

    /** One option a product offers. */
    public record OptionDef(String product, String code, String label, String kind, String benefitType,
            String exclusiveGroup, String pricingBasis, BigDecimal loadingPercent, BigDecimal minCover,
            BigDecimal maxCover, BigDecimal coverStep, String description, LocalDate effectiveFrom,
            List<RateBand> rates) {
    }

    /** An option's monthly rate per 1,000 of cover for main insured ages {@code ageFrom}–{@code ageTo}. */
    public record RateBand(int ageFrom, int ageTo, BigDecimal ratePerMille) {
    }

    /** One priced option on a quote. */
    public record OptionLine(String code, String label, String benefitType, BigDecimal coverAmount,
            BigDecimal monthlyPremium, String basis) {
    }

    /** A plan price after the product factors: rated premium × term factor = plan premium; plus the options. */
    public record Pricing(BigDecimal ratedPremium, Integer termYears, boolean termChosen, BigDecimal termFactor,
            BigDecimal planPremium, List<OptionLine> options, BigDecimal total) {

        public BigDecimal optionsPremium() {
            return options.stream().map(OptionLine::monthlyPremium).reduce(BigDecimal.ZERO, BigDecimal::add);
        }
    }

    /** An option elected on a policy. */
    public record Election(String code, String label, String benefitType, BigDecimal coverAmount,
            BigDecimal monthlyPremium, LocalDate electedOn, String quoteRef, Integer quoteVersion, String status) {
    }

    /** What a claim pays: the cover claimed, the accident uplift and any additional life cover, with the basis. */
    public record ClaimParts(BigDecimal base, BigDecimal accidentUplift, BigDecimal additionalLife,
            BigDecimal savingsTopUp, String basis) {

        public BigDecimal extra() {
            return accidentUplift.add(additionalLife).add(savingsTopUp);
        }

        public BigDecimal total() {
            return base.add(extra());
        }
    }

    /** A product's claim features (funeral maximum, accident uplift). */
    public record ClaimFeature(String product, String accidentClaimType, BigDecimal accidentMultiplier,
            Integer accidentWaitingDays, BigDecimal maxCoverPerLife, String note) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;

    public ProductOptions(JdbcTemplate jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    // ── catalogue ────────────────────────────────────────────────────────────────────────────────

    /** The active options of a product (all products when {@code product} is blank), with their rates. */
    public List<OptionDef> catalogue(String product) {
        List<Map<String, Object>> rows = product == null || product.isBlank()
                ? jdbc.queryForList("select * from prod_option where active = 1 order by product, display_order, id")
                : jdbc.queryForList("select * from prod_option where active = 1 and product = ? order by display_order,"
                        + " id", product.trim());
        List<OptionDef> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            out.add(def(r));
        }
        return out;
    }

    /** Term factors per product: {product, termYears, factor, maxEndAge, effectiveFrom, status}. */
    public List<Map<String, Object>> termFactors(String product) {
        return product == null || product.isBlank()
                ? jdbc.queryForList("select product, term_years termYears, factor, max_end_age maxEndAge, effective_from"
                        + " effectiveFrom, status from prod_term_factor order by product, term_years")
                : jdbc.queryForList("select product, term_years termYears, factor, max_end_age maxEndAge, effective_from"
                        + " effectiveFrom, status from prod_term_factor where product = ? order by term_years", product);
    }

    public Optional<ClaimFeature> claimFeature(String product) {
        return jdbc.queryForList("select * from prod_claim_feature where product = ?", product).stream().findFirst()
                .map(r -> new ClaimFeature(str(r, "product"), str(r, "accident_claim_type"),
                        dec(r, "accident_multiplier"), r.get(key(r, "accident_waiting_days")) == null ? null
                                : ((Number) r.get(key(r, "accident_waiting_days"))).intValue(),
                        dec(r, "max_cover_per_life"), str(r, "note")));
    }

    public List<ClaimFeature> claimFeatures() {
        List<ClaimFeature> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select product from prod_claim_feature order by product")) {
            claimFeature(str(r, "product")).ifPresent(out::add);
        }
        return out;
    }

    // ── pricing ──────────────────────────────────────────────────────────────────────────────────

    /**
     * The plan price for {@code tier}: the rated (or flat) premium × the term factor, then each requested option
     * ({@code body.options}: codes, or {code, coverAmount}). Refuses an unknown option, two options of one exclusive
     * group (Term Life: cashback or return of premium), a cover outside the option's limits, a term the product does not
     * sell or one that would run past the term's latest age, and a plan above the product's maximum cover per life.
     */
    public Pricing price(CoverTier tier, BigDecimal ratedPremium, LocalDate mainDateOfBirth, LocalDate on,
            JsonNode body) {
        String product = tier.getProduct().getName();
        LocalDate day = on == null ? com.nsure.common.BusinessTime.today() : on;
        claimFeature(product).ifPresent(f -> {
            if (f.maxCoverPerLife() != null && BigDecimal.valueOf(tier.getCoverAmount()).compareTo(f.maxCoverPerLife()) > 0) {
                throw new IllegalArgumentException("The " + tier.getName() + " plan's cover of "
                        + Money.display(BigDecimal.valueOf(tier.getCoverAmount())) + " is above the " + product
                        + " maximum of " + Money.display(f.maxCoverPerLife()) + " per life (section 06): it cannot be"
                        + " sold. Choose a plan within the maximum, with additional life cover if more is needed.");
            }
        });
        Integer requestedTerm = term(body);
        List<Integer> saleable = termOptions(product);
        if (requestedTerm != null && !saleable.isEmpty() && !saleable.contains(requestedTerm)) {
            // A well-formed term the product does not sell breaks a product rule (422), as at application capture; only
            // a term that is not a number of years is an invalid request (400).
            throw new IllegalArgumentException(product + " is sold with terms of "
                    + saleable.stream().map(String::valueOf).reduce((a, b) -> a + ", " + b).orElse("") + " years.");
        }
        Integer termYears = requestedTerm != null ? requestedTerm
                : saleable.stream().max(Integer::compareTo).orElse(null);
        BigDecimal factor = BigDecimal.ONE;
        Map<String, Object> factorRow = termYears == null ? null : factorRow(product, termYears, day);
        if (factorRow == null && termYears != null && hasTermFactors(product)) {
            throw new IllegalArgumentException(product + " has no approved rating factor for a " + termYears
                    + "-year term.");
        }
        if (factorRow != null) {
            factor = dec(factorRow, "factor");
            Object maxEnd = factorRow.get(key(factorRow, "max_end_age"));
            if (maxEnd != null && mainDateOfBirth != null) {
                int age = ProductRules.age("LAST_BIRTHDAY", mainDateOfBirth, day);
                if (age + termYears > ((Number) maxEnd).intValue()) {
                    throw new IllegalArgumentException("A " + termYears + "-year term from age " + age + " would run to "
                            + (age + termYears) + ", past the latest age of " + maxEnd + " for " + product
                            + ". Choose a shorter term.");
                }
            }
        }
        BigDecimal plan = ratedPremium.multiply(factor).setScale(2, RoundingMode.HALF_UP);
        List<OptionLine> lines = options(product, plan, mainDateOfBirth, day, body == null ? null : body.get("options"));
        BigDecimal total = plan.add(lines.stream().map(OptionLine::monthlyPremium).reduce(BigDecimal.ZERO, BigDecimal::add))
                .setScale(2, RoundingMode.HALF_UP);
        return new Pricing(ratedPremium.setScale(2, RoundingMode.HALF_UP), termYears, requestedTerm != null, factor,
                plan, lines, total);
    }

    /** True when the term changes the price (the product has term factors that are not all equal). */
    public boolean termAffectsPrice(String product) {
        Integer distinct = jdbc.queryForObject("select count(distinct factor) from prod_term_factor where product = ?"
                + " and status = 'APPROVED'", Integer.class, product);
        return distinct != null && distinct > 1;
    }

    private boolean hasTermFactors(String product) {
        Integer n = jdbc.queryForObject("select count(*) from prod_term_factor where product = ? and status = 'APPROVED'",
                Integer.class, product);
        return n != null && n > 0;
    }

    private Map<String, Object> factorRow(String product, int termYears, LocalDate on) {
        return jdbc.queryForList("select factor, max_end_age from prod_term_factor where product = ? and term_years = ?"
                        + " and status = 'APPROVED' and effective_from <= ? order by effective_from desc", product,
                termYears, Date.valueOf(on)).stream().findFirst().orElse(null);
    }

    /** The saleable terms the product's servicing rule lists (empty when the product has no selected term). */
    public List<Integer> termOptions(String product) {
        List<String> found = jdbc.queryForList("select term_options from prod_servicing_rule where product = ?",
                String.class, product);
        List<Integer> out = new ArrayList<>();
        if (!found.isEmpty() && found.get(0) != null) {
            for (String part : found.get(0).split(",")) {
                if (!part.isBlank()) {
                    out.add(Integer.parseInt(part.trim()));
                }
            }
        }
        return out;
    }

    private static Integer term(JsonNode body) {
        if (body == null || !body.hasNonNull("termYears") || body.get("termYears").asText().isBlank()) {
            return null;
        }
        String text = body.get("termYears").asText().trim();
        if (!text.matches("\\d{1,2}")) {
            throw new com.nsure.common.exception.InvalidFieldException("termYears", "termYears must be a number of years.");
        }
        return Integer.parseInt(text);
    }

    private List<OptionLine> options(String product, BigDecimal plan, LocalDate mainDateOfBirth, LocalDate on,
            JsonNode requested) {
        List<OptionLine> lines = new ArrayList<>();
        if (requested == null || requested.isNull() || (requested.isArray() && requested.isEmpty())) {
            return lines;
        }
        if (!requested.isArray()) {
            throw new com.nsure.common.exception.InvalidFieldException("options",
                    "options must be a list of option codes or {code, coverAmount}.");
        }
        Map<String, OptionDef> offered = new LinkedHashMap<>();
        for (OptionDef def : catalogue(product)) {
            if (!def.effectiveFrom().isAfter(on)) {
                offered.put(def.code(), def);
            }
        }
        Set<String> seen = new LinkedHashSet<>();
        Map<String, String> groups = new LinkedHashMap<>();
        for (JsonNode item : requested) {
            String code = (item.isObject() ? item.path("code").asText("") : item.asText("")).trim()
                    .toUpperCase(Locale.ROOT);
            if (code.isEmpty()) {
                continue;
            }
            OptionDef def = offered.get(code);
            if (def == null) {
                throw new IllegalArgumentException("'" + code + "' is not an option of " + product + "."
                        + (offered.isEmpty() ? " It has no options." : " Options: " + String.join(", ", offered.keySet()) + "."));
            }
            if (!seen.add(code)) {
                throw new IllegalArgumentException(def.label() + " was chosen twice.");
            }
            if (def.exclusiveGroup() != null && groups.containsKey(def.exclusiveGroup())) {
                throw new IllegalArgumentException(def.label() + " and " + groups.get(def.exclusiveGroup()) + " are"
                        + " alternatives on " + product + ": a policy elects at most one of them (product rule"
                        + " survivalBenefitElection ONE_OF, demo default pending D05).");
            }
            if (def.exclusiveGroup() != null) {
                groups.put(def.exclusiveGroup(), def.label());
            }
            BigDecimal cover = null;
            if (KIND_COVER.equals(def.kind())) {
                cover = item.isObject() && item.hasNonNull("coverAmount") ? amount(item.get("coverAmount"), def) : null;
                if (cover == null) {
                    throw new com.nsure.common.exception.InvalidFieldException("options",
                            def.label() + " needs a coverAmount between " + Money.display(def.minCover()) + " and "
                                    + Money.display(def.maxCover()) + ".");
                }
                if ((def.minCover() != null && cover.compareTo(def.minCover()) < 0)
                        || (def.maxCover() != null && cover.compareTo(def.maxCover()) > 0)) {
                    throw new IllegalArgumentException(def.label() + " is available from " + Money.display(def.minCover())
                            + " up to " + Money.display(def.maxCover()) + "; " + Money.display(cover) + " was asked.");
                }
                if (def.coverStep() != null && def.coverStep().signum() > 0
                        && cover.remainder(def.coverStep()).signum() != 0) {
                    throw new IllegalArgumentException(def.label() + " is sold in steps of "
                            + Money.display(def.coverStep()) + ".");
                }
            }
            lines.add(priceOne(def, plan, cover, mainDateOfBirth, on));
        }
        return lines;
    }

    private static BigDecimal amount(JsonNode node, OptionDef def) {
        try {
            return new BigDecimal(node.asText().trim()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException ex) {
            throw new com.nsure.common.exception.InvalidFieldException("options", def.label()
                    + ": coverAmount must be a number.");
        }
    }

    private OptionLine priceOne(OptionDef def, BigDecimal plan, BigDecimal cover, LocalDate mainDateOfBirth,
            LocalDate on) {
        if (RATE_PER_MILLE.equals(def.pricingBasis())) {
            if (mainDateOfBirth == null) {
                throw new IllegalArgumentException(def.label() + " is rated by age: the main insured's date of birth is"
                        + " needed.");
            }
            int age = ProductRules.age("LAST_BIRTHDAY", mainDateOfBirth, on);
            RateBand band = def.rates().stream().filter(b -> b.ageFrom() <= age && age <= b.ageTo()).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("No rate for " + def.label() + " at age " + age
                            + " (rated for ages " + def.rates().stream().mapToInt(RateBand::ageFrom).min().orElse(0)
                            + "–" + def.rates().stream().mapToInt(RateBand::ageTo).max().orElse(0) + ")."));
            BigDecimal premium = cover.divide(THOUSAND, 6, RoundingMode.HALF_UP).multiply(band.ratePerMille())
                    .setScale(2, RoundingMode.HALF_UP);
            return new OptionLine(def.code(), def.label(), def.benefitType(), cover, premium,
                    Money.display(cover) + " at " + band.ratePerMille().stripTrailingZeros().toPlainString()
                            + " per 1,000 a month (age " + age + ", band " + band.ageFrom() + "–" + band.ageTo() + ")");
        }
        BigDecimal percent = def.loadingPercent() == null ? BigDecimal.ZERO : def.loadingPercent();
        BigDecimal premium = plan.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_UP);
        return new OptionLine(def.code(), def.label(), def.benefitType(), cover, premium,
                percent.stripTrailingZeros().toPlainString() + "% of the plan premium " + Money.display(plan));
    }

    /** The options as stored on a quote's inputs: [{code, coverAmount?}]. */
    public ArrayNode inputs(Pricing pricing) {
        ArrayNode out = mapper.createArrayNode();
        for (OptionLine line : pricing.options()) {
            ObjectNode node = out.addObject();
            node.put("code", line.code());
            if (line.coverAmount() != null) {
                node.put("coverAmount", line.coverAmount().toPlainString());
            }
        }
        return out;
    }

    /** The priced options as stored on a quote's trace. */
    public ArrayNode trace(Pricing pricing) {
        ArrayNode out = mapper.createArrayNode();
        for (OptionLine line : pricing.options()) {
            ObjectNode node = out.addObject();
            node.put("code", line.code());
            node.put("label", line.label());
            node.put("benefitType", line.benefitType());
            if (line.coverAmount() != null) {
                node.put("coverAmount", line.coverAmount().toPlainString());
            }
            node.put("monthlyPremium", line.monthlyPremium().toPlainString());
            node.put("basis", line.basis());
        }
        return out;
    }

    /** The options a stored quote priced (empty for quotes from before options). */
    public List<OptionLine> fromTrace(JsonNode trace) {
        List<OptionLine> out = new ArrayList<>();
        for (JsonNode n : trace.path("options")) {
            out.add(new OptionLine(n.path("code").asText(), n.path("label").asText(), n.path("benefitType").asText(null),
                    n.hasNonNull("coverAmount") ? new BigDecimal(n.get("coverAmount").asText()) : null,
                    new BigDecimal(n.path("monthlyPremium").asText("0")), n.path("basis").asText("")));
        }
        return out;
    }

    // ── elections on policies ───────────────────────────────────────────────────────────────────

    /** Records the options a policy is issued with (idempotent per policy and option). */
    public void recordElections(String policyRef, List<OptionLine> lines, String quoteRef, Integer quoteVersion,
            String actor) {
        LocalDate today = com.nsure.common.BusinessTime.today();
        for (OptionLine line : lines) {
            Integer existing = jdbc.queryForObject("select count(*) from pol_option_election where policy_ref = ? and"
                    + " option_code = ?", Integer.class, policyRef, line.code());
            if (existing != null && existing > 0) {
                continue;
            }
            jdbc.update("insert into pol_option_election (policy_ref, option_code, option_label, benefit_type,"
                    + " cover_amount, monthly_premium, elected_on, quote_ref, quote_version, status, recorded_by,"
                    + " recorded_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)", policyRef, line.code(),
                    clip(line.label(), 150), line.benefitType(), line.coverAmount(), line.monthlyPremium(),
                    Date.valueOf(today), quoteRef, quoteVersion, actor == null ? "system" : clip(actor, 100),
                    Timestamp.valueOf(LocalDateTime.now()));
        }
    }

    public void recordFromQuote(String policyRef, Quote quote, String actor) {
        try {
            recordElections(policyRef, fromTrace(mapper.readTree(quote.getTraceJson())), quote.getRef(),
                    quote.getVersionNo(), actor);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Quote " + quote.getRef() + " cannot be read", ex);
        }
    }

    public List<Election> elections(String policyRef) {
        List<Election> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select * from pol_option_election where policy_ref = ? order by"
                + " id", policyRef)) {
            Object elected = r.get(key(r, "elected_on"));
            out.add(new Election(str(r, "option_code"), str(r, "option_label"), str(r, "benefit_type"),
                    dec(r, "cover_amount"), dec(r, "monthly_premium"),
                    elected instanceof java.sql.Date d ? d.toLocalDate() : elected == null ? null
                            : LocalDate.parse(elected.toString().substring(0, 10)),
                    str(r, "quote_ref"), r.get(key(r, "quote_version")) == null ? null
                            : ((Number) r.get(key(r, "quote_version"))).intValue(), str(r, "status")));
        }
        return out;
    }

    /** True when the product sells {@code benefitType} as an option a policy has to elect. */
    public boolean optional(String product, String benefitType) {
        Integer n = jdbc.queryForObject("select count(*) from prod_option where product = ? and benefit_type = ?"
                + " and active = 1", Integer.class, product, benefitType);
        return n != null && n > 0;
    }

    /** True when the policy elected the benefit at issue, or added it later as a rider by endorsement. */
    public boolean elected(String policyRef, String benefitType) {
        Integer n = jdbc.queryForObject("select count(*) from pol_option_election where policy_ref = ? and benefit_type = ?"
                + " and status = 'ACTIVE'", Integer.class, policyRef, benefitType);
        if (n != null && n > 0) {
            return true;
        }
        Integer riders = jdbc.queryForObject("select count(*) from pol_rider where policy_ref = ? and rider_code = ?",
                Integer.class, policyRef, benefitType);
        return riders != null && riders > 0;
    }

    /** A product benefit rule applies to a policy unless it is an option the policy did not elect (PACK-TERM). */
    public boolean honours(InsurancePolicy policy, String benefitType) {
        return !optional(policy.getProduct(), benefitType) || elected(policy.getRef(), benefitType);
    }

    /** The monthly premium of the options elected on a policy (the plan premium is the rest). */
    public BigDecimal optionsPremium(String policyRef) {
        BigDecimal sum = jdbc.queryForObject("select coalesce(sum(monthly_premium), 0) from pol_option_election where"
                + " policy_ref = ? and status = 'ACTIVE'", BigDecimal.class, policyRef);
        return sum == null ? BigDecimal.ZERO : sum;
    }

    /** The plan premium of a policy: its premium less the elected options (never below zero). */
    public BigDecimal planPremium(InsurancePolicy policy) {
        BigDecimal premium = policy.getPremium() == null ? BigDecimal.ZERO : policy.getPremium();
        return premium.subtract(optionsPremium(policy.getRef())).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
    }

    // ── claims ───────────────────────────────────────────────────────────────────────────────────

    /**
     * The immediate waiting period for an accident claim on a product with accident cover from day one (PACK-FUN:
     * "accident waiting is immediate"), or null when the product's ordinary waiting period applies.
     */
    public Integer accidentWaitingDays(String product, String claimType) {
        return claimFeature(product)
                .filter(f -> f.accidentClaimType() != null && claimType != null
                        && f.accidentClaimType().equalsIgnoreCase(claimType.trim()))
                .map(ClaimFeature::accidentWaitingDays).orElse(null);
    }

    /**
     * What a claim pays beside the cover claimed (PACK-FUN, RFP-ENDOW): the accident uplift on an accident claim
     * (double accidental benefit: the cover × the multiplier; the uplift applies to the funeral cover only, not to
     * additional life cover — stacking is decision D05), the additional life cover elected on the policy when the main
     * insured dies, and for a savings policy the excess of the savings account over the sum assured.
     */
    public ClaimParts claimParts(InsurancePolicy policy, String claimType, Long coveredLifeId, boolean mainInsured,
            BigDecimal base) {
        BigDecimal cover = base == null ? BigDecimal.ZERO : base;
        String type = claimType == null ? "" : claimType.trim();
        List<String> basis = new ArrayList<>();
        BigDecimal uplift = BigDecimal.ZERO;
        Optional<ClaimFeature> feature = claimFeature(policy.getProduct());
        if (feature.isPresent() && feature.get().accidentClaimType() != null
                && feature.get().accidentClaimType().equalsIgnoreCase(type) && feature.get().accidentMultiplier() != null
                && feature.get().accidentMultiplier().compareTo(BigDecimal.ONE) > 0) {
            uplift = cover.multiply(feature.get().accidentMultiplier().subtract(BigDecimal.ONE))
                    .setScale(2, RoundingMode.HALF_UP);
            basis.add("accident uplift " + feature.get().accidentMultiplier().stripTrailingZeros().toPlainString()
                    + " × " + Money.display(cover) + " = +" + Money.display(uplift));
        }
        BigDecimal additional = BigDecimal.ZERO;
        if (mainInsured && DEATH_CLAIMS.contains(type.toLowerCase(Locale.ROOT))) {
            for (Election e : elections(policy.getRef())) {
                if ("ACTIVE".equals(e.status()) && "ADDITIONAL_LIFE".equals(e.benefitType()) && e.coverAmount() != null) {
                    additional = additional.add(e.coverAmount());
                    basis.add(e.label() + " +" + Money.display(e.coverAmount()));
                }
            }
        }
        BigDecimal savings = BigDecimal.ZERO;
        if (mainInsured && DEATH_CLAIMS.contains(type.toLowerCase(Locale.ROOT))) {
            List<BigDecimal> balance = jdbc.queryForList("select balance from sav_account where policy_ref = ? and"
                    + " status = 'OPEN'", BigDecimal.class, policy.getRef());
            if (!balance.isEmpty() && balance.get(0) != null && balance.get(0).compareTo(cover) > 0) {
                savings = balance.get(0).subtract(cover).setScale(2, RoundingMode.HALF_UP);
                basis.add("savings account " + Money.display(balance.get(0)) + " above the sum assured: +"
                        + Money.display(savings));
            }
        }
        return new ClaimParts(cover, uplift, additional, savings, basis.isEmpty() ? null
                : "Cover " + Money.display(cover) + "; " + String.join("; ", basis));
    }

    // ── administration ──────────────────────────────────────────────────────────────────────────

    /** {product, code, loadingPercent?, minCover?, maxCover?, active?}: changes an option's terms (audited by caller). */
    public OptionDef update(JsonNode body, String actor) {
        String product = body.path("product").asText("").trim();
        String code = body.path("code").asText("").trim().toUpperCase(Locale.ROOT);
        List<Map<String, Object>> rows = jdbc.queryForList("select * from prod_option where product = ? and option_code"
                + " = ?", product, code);
        if (rows.isEmpty()) {
            throw new com.nsure.common.exception.NotFoundException("Option " + code + " of " + product + " not found");
        }
        Map<String, Object> r = rows.get(0);
        BigDecimal loading = body.hasNonNull("loadingPercent") ? new BigDecimal(body.get("loadingPercent").asText())
                : dec(r, "loading_percent");
        BigDecimal min = body.hasNonNull("minCover") ? new BigDecimal(body.get("minCover").asText()) : dec(r, "min_cover");
        BigDecimal max = body.hasNonNull("maxCover") ? new BigDecimal(body.get("maxCover").asText()) : dec(r, "max_cover");
        if (loading != null && (loading.signum() < 0 || loading.compareTo(HUNDRED) > 0)) {
            throw new IllegalArgumentException("The loading must be 0–100% of the plan premium.");
        }
        if (min != null && max != null && min.compareTo(max) > 0) {
            throw new IllegalArgumentException("The smallest cover cannot be above the largest.");
        }
        if ("ADDITIONAL_LIFE".equals(str(r, "benefit_type")) && max != null
                && max.compareTo(BigDecimal.valueOf(250_000)) > 0) {
            throw new IllegalArgumentException("Section 06: optional life cover is up to 250,000.");
        }
        int active = body.has("active") ? (body.path("active").asBoolean(true) ? 1 : 0)
                : ((Number) r.get(key(r, "active"))).intValue();
        jdbc.update("update prod_option set loading_percent = ?, min_cover = ?, max_cover = ?, active = ?, updated_by = ?,"
                + " updated_at = ? where product = ? and option_code = ?", loading, min, max, active, clip(actor, 100),
                Timestamp.valueOf(LocalDateTime.now()), product, code);
        return def(jdbc.queryForMap("select * from prod_option where product = ? and option_code = ?", product, code));
    }

    // ── internals ────────────────────────────────────────────────────────────────────────────────

    private OptionDef def(Map<String, Object> r) {
        String product = str(r, "product");
        String code = str(r, "option_code");
        List<RateBand> rates = new ArrayList<>();
        for (Map<String, Object> b : jdbc.queryForList("select age_from, age_to, rate_per_mille from prod_option_rate"
                + " where product = ? and option_code = ? and status = 'APPROVED' order by age_from", product, code)) {
            rates.add(new RateBand(((Number) b.get(key(b, "age_from"))).intValue(),
                    ((Number) b.get(key(b, "age_to"))).intValue(), dec(b, "rate_per_mille")));
        }
        Object from = r.get(key(r, "effective_from"));
        LocalDate effective = from instanceof java.sql.Date d ? d.toLocalDate()
                : from == null ? LocalDate.of(2000, 1, 1) : LocalDate.parse(from.toString().substring(0, 10));
        return new OptionDef(product, code, str(r, "label"), str(r, "option_kind"), str(r, "benefit_type"),
                str(r, "exclusive_group"), str(r, "pricing_basis"), dec(r, "loading_percent"), dec(r, "min_cover"),
                dec(r, "max_cover"), dec(r, "cover_step"), str(r, "description"), effective, rates);
    }

    /** Column keys come back upper case from H2 and lower case from MySQL. */
    private static String key(Map<String, Object> row, String column) {
        if (row.containsKey(column)) {
            return column;
        }
        String upper = column.toUpperCase(Locale.ROOT);
        return row.containsKey(upper) ? upper : column;
    }

    private static String str(Map<String, Object> row, String column) {
        Object v = row.get(key(row, column));
        return v == null ? null : v.toString();
    }

    private static BigDecimal dec(Map<String, Object> row, String column) {
        Object v = row.get(key(row, column));
        return v == null ? null : new BigDecimal(v.toString());
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
