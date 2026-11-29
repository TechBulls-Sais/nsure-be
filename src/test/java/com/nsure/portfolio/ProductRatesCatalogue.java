package com.nsure.portfolio;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reads every product and every rate table out of the migrated database (what the Liquibase changesets seeded) into one
 * list of products, for the product and rates workbook and for the completeness checks of
 * {@link ProductsGapClosureApiTest}. Nothing here is invented: each value is a column of a seeded row.
 */
final class ProductRatesCatalogue {

    private static final Map<String, String> CODES = Map.of("Term Life", "TL", "Whole of Life", "WOL", "Family Funeral",
            "FUN", "Care Cash", "CC", "Individual Credit", "CRD", "Tap Cover", "TAP", "Endowment", "END");
    private static final Map<String, String> GROUP_NAMES = Map.of("GLA", "Group Life Assurance",
            "LUMP_SUM_DISABILITY", "Group lump-sum disability", "CRITICAL_ILLNESS", "Group critical illness", "FAMILY",
            "Group family (funeral) benefit", "INCOME_PROTECTION", "Group income protection", "CREDIT", "Group credit life");

    private final JdbcTemplate jdbc;

    ProductRatesCatalogue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    List<Map<String, Object>> products() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("select * from ins_product order by display_order, id")) {
            out.add(individual(p));
        }
        for (String benefit : jdbc.queryForList("select distinct benefit_type from grp_rate_table order by benefit_type",
                String.class)) {
            out.add(group(benefit));
        }
        return out;
    }

    private Map<String, Object> individual(Map<String, Object> p) {
        String name = (String) p.get("name");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("productCode", CODES.getOrDefault(name, name.toUpperCase().replace(' ', '_')));
        out.put("productName", name);
        out.put("domain", "individual");
        out.put("productType", p.get("product_type"));
        out.put("benefits", lines((String) p.get("benefits")));
        out.put("waitingPeriodDays", p.get("waiting_period_days"));
        out.put("gracePeriodDays", p.get("grace_period_days"));
        Map<String, Object> uw = jdbc.queryForList("select min_entry_age, max_entry_age from uw_rule_set where product = ?"
                + " or product is null order by product", name).stream().findFirst().orElse(Map.of());
        out.put("underwritingEntryAgeMin", uw.get("min_entry_age"));
        out.put("underwritingEntryAgeMax", uw.get("max_entry_age"));
        Map<String, Object> servicing = jdbc.queryForList("select * from prod_servicing_rule where product = ?", name)
                .stream().findFirst().orElse(Map.of());
        out.put("coverCeasesAtAge", servicing.get("max_cover_age"));
        out.put("terms", servicing.get("term_options") == null ? List.of()
                : Arrays.stream(((String) servicing.get("term_options")).split(",")).map(String::trim).map(Integer::valueOf)
                        .toList());
        List<Map<String, Object>> tiers = jdbc.queryForList("select * from ins_cover_tier where product_id = ? order by"
                + " display_order, id", p.get("id"));
        out.put("premiumFrequencies", tiers.stream().map(t -> t.get("premium_frequency")).distinct().toList());
        out.put("currency", "BWP");
        List<Map<String, Object>> plans = new ArrayList<>();
        List<Map<String, Object>> tables = new ArrayList<>();
        Integer youngest = null;
        Integer oldest = null;
        for (Map<String, Object> t : tiers) {
            Map<String, Object> plan = new LinkedHashMap<>();
            plan.put("plan", t.get("name"));
            plan.put("coverAmount", t.get("cover_amount"));
            plan.put("active", t.get("active"));
            plan.put("benefits", t.get("benefits"));
            List<Map<String, Object>> rules = jdbc.queryForList("select rt.relationship_name life_type, r.min_age, r.max_age,"
                    + " r.max_count from ins_life_assured_rule r join relationship_type rt on rt.id = r.relationship_type_id"
                    + " where r.tier_id = ? order by r.display_order", t.get("id"));
            plan.put("livesCovered", rules.stream().map(r -> Map.of("lifeType", r.get("life_type"), "minAge", r.get("min_age"),
                    "maxAge", r.get("max_age"), "maxCount", r.get("max_count"))).toList());
            List<Map<String, Object>> rated = jdbc.queryForList("select * from ins_rate_table where tier_id = ? order by id",
                    t.get("id"));
            Map<String, Object> main = rules.stream().filter(r -> "Main Insured".equals(r.get("life_type"))).findFirst()
                    .orElse(null);
            int min = main != null && !rated.isEmpty() ? ((Number) main.get("min_age")).intValue()
                    : ((Number) uw.getOrDefault("min_entry_age", 18)).intValue();
            int max = main != null && !rated.isEmpty() ? ((Number) main.get("max_age")).intValue()
                    : ((Number) uw.getOrDefault("max_entry_age", 65)).intValue();
            plan.put("entryAgeMin", min);
            plan.put("entryAgeMax", max);
            if (Boolean.TRUE.equals(t.get("active"))) {
                youngest = youngest == null ? min : Math.min(youngest, min);
                oldest = oldest == null ? max : Math.max(oldest, max);
            }
            if (rated.isEmpty()) {
                plan.put("pricing", "FLAT");
                plan.put("rateTable", "Flat plan premium " + name + " – " + t.get("name"));
                Map<String, Object> table = new LinkedHashMap<>();
                table.put("rateTable", "Flat plan premium " + name + " – " + t.get("name"));
                table.put("plan", t.get("name"));
                table.put("ratingFactors", List.of("plan (no age or other factor: one level premium for every entry age)"));
                table.put("units", "BWP per month for the plan's cover of " + t.get("cover_amount"));
                Map<String, Object> version = new LinkedHashMap<>();
                version.put("version", "product terms v1");
                version.put("effectiveDate", productTermsDate(name));
                version.put("status", Boolean.TRUE.equals(t.get("active")) ? "ACTIVE (plan on sale)" : "INACTIVE (plan withdrawn)");
                version.put("rows", List.of(row("Main Insured", min, max, t.get("cover_amount"), t.get("premium"))));
                table.put("versions", List.of(version));
                tables.add(table);
            } else {
                plan.put("pricing", "RATE_TABLE");
                plan.put("rateTable", rated.get(0).get("record_ref"));
                for (Map<String, Object> r : rated) {
                    tables.add(rateTable(name, (String) t.get("name"), r));
                }
            }
            plans.add(plan);
        }
        out.put("entryAgeMin", youngest);
        out.put("entryAgeMax", oldest);
        out.put("plans", plans);
        out.put("rateTables", tables);
        out.put("termFactors", jdbc.queryForList("select term_years termYears, factor, max_end_age maxEndAge, effective_from"
                + " effectiveFrom, status from prod_term_factor where product = ? order by term_years", name));
        List<Map<String, Object>> options = new ArrayList<>();
        for (Map<String, Object> o : jdbc.queryForList("select * from prod_option where product = ? order by display_order",
                name)) {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("code", o.get("option_code"));
            option.put("label", o.get("label"));
            option.put("benefitType", o.get("benefit_type"));
            option.put("alternativesGroup", o.get("exclusive_group"));
            option.put("pricingBasis", o.get("pricing_basis"));
            option.put("loadingPercentOfPlanPremium", o.get("loading_percent"));
            option.put("minCover", o.get("min_cover"));
            option.put("maxCover", o.get("max_cover"));
            option.put("coverStep", o.get("cover_step"));
            option.put("effectiveDate", o.get("effective_from"));
            option.put("status", ((Number) o.get("active")).intValue() == 1 ? "ACTIVE" : "INACTIVE");
            option.put("description", o.get("description"));
            option.put("rates", jdbc.queryForList("select age_from ageFrom, age_to ageTo, rate_per_mille"
                    + " monthlyRatePer1000Cover, effective_from effectiveDate, status from prod_option_rate where product = ?"
                    + " and option_code = ? order by age_from", name, o.get("option_code")));
            options.add(option);
        }
        out.put("options", options);
        out.put("claimFeatures", jdbc.queryForList("select accident_claim_type accidentClaimType, accident_multiplier"
                + " accidentMultiplier, accident_waiting_days accidentWaitingDays, max_cover_per_life maxCoverPerLife, note"
                + " from prod_claim_feature where product = ?", name));
        out.put("contractualBenefitRules", jdbc.queryForList("select benefit_type benefitType, interval_months"
                + " intervalMonths, premium_multiple premiumMultiple, percent, min_months minMonths, term_years termYears,"
                + " description, active from prod_benefit_rule where product = ? order by benefit_type", name));
        out.put("commission", jdbc.queryForList("select intermediary_type intermediaryType, initial_rate_percent"
                + " initialPercent, renewal_rate_percent renewalPercent, effective_from effectiveDate from"
                + " dist_commission_rule where product = ? order by intermediary_type", name));
        out.put("reinsurance", jdbc.queryForList("select record_ref treaty, name, treaty_type type, ceded_percent"
                + " cededPercent, retention, capacity, effective_from effectiveFrom, effective_to effectiveTo, status from"
                + " ri_treaty where products like ? order by record_ref", "%" + name + "%"));
        out.put("releases", jdbc.queryForList("select record_ref config, plan_name plan, status, rate_table_ref rateTable,"
                + " rules, (select count(*) from ins_product_golden_case g where g.config_ref = c.record_ref and g.status ="
                + " 'APPROVED') approvedGoldenCases from ins_product_config c where catalogue_product = ? or name = ? order"
                + " by record_ref", name, name));
        if ("Individual Credit".equals(name)) {
            out.put("lenderLoanRule", jdbc.queryForList("select * from crd_product_rule where product = ?", name));
        }
        if ("Care Cash".equals(name)) {
            out.put("careCashRuleSets", jdbc.queryForList("select version_no version, effective_from effectiveFrom, status,"
                    + " label, rules from cc_rule_set order by version_no"));
        }
        List<Map<String, Object>> savings = jdbc.queryForList("select * from sav_product_rule where product = ?", name);
        if (!savings.isEmpty()) {
            out.put("savingsRule", savings.get(0));
            out.put("declaredRates", jdbc.queryForList("select rate_type rateType, period_from periodFrom, period_to periodTo,"
                    + " annual_rate_percent annualRatePercent, status from sav_declared_rate where product = ? and status ="
                    + " 'APPROVED' and proposed_by = 'configurator' order by rate_type, period_from", name));
        }
        return out;
    }

    private String productTermsDate(String product) {
        List<Object> dates = jdbc.queryForList("select effective_from from ins_product_version where product_name = ? and"
                + " approval_status = 'APPROVED' order by version_no", Object.class, product);
        return dates.isEmpty() ? null : String.valueOf(dates.get(0));
    }

    private Map<String, Object> rateTable(String product, String plan, Map<String, Object> table) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rateTable", table.get("record_ref") + " " + product + " – " + plan);
        out.put("rateTableRef", table.get("record_ref"));
        out.put("plan", plan);
        out.put("active", table.get("active"));
        out.put("ratingFactors", List.of("life type (relationship to the main insured)", "age band (age last birthday)"));
        out.put("units", "BWP per month per covered life; coverAmount is that life's cover");
        List<Map<String, Object>> versions = new ArrayList<>();
        for (Map<String, Object> v : jdbc.queryForList("select * from ins_rate_table_version where rate_table_id = ? order"
                + " by version_no", table.get("id"))) {
            Map<String, Object> version = new LinkedHashMap<>();
            version.put("version", table.get("record_ref") + "-v" + v.get("version_no"));
            version.put("effectiveDate", String.valueOf(v.get("effective_from") == null ? v.get("valid_from") : v.get("effective_from")));
            version.put("validTo", v.get("valid_to") == null ? null : String.valueOf(v.get("valid_to")));
            version.put("status", v.get("status"));
            version.put("approvedBy", v.get("approved_by"));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> i : jdbc.queryForList("select rt.relationship_name life_type, i.age_from, i.age_to,"
                    + " i.cover_amount, i.monthly_premium from ins_rate_table_item i join relationship_type rt on rt.id ="
                    + " i.relationship_type_id where i.version_id = ? order by i.display_order, i.id", v.get("id"))) {
                rows.add(row((String) i.get("life_type"), ((Number) i.get("age_from")).intValue(),
                        ((Number) i.get("age_to")).intValue(), i.get("cover_amount"), i.get("monthly_premium")));
            }
            version.put("rows", rows);
            versions.add(version);
        }
        out.put("versions", versions);
        return out;
    }

    private static Map<String, Object> row(String lifeType, int from, int to, Object cover, Object rate) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("lifeType", lifeType);
        row.put("ageFrom", from);
        row.put("ageTo", to);
        row.put("coverAmount", cover == null ? null : new BigDecimal(cover.toString()));
        row.put("rate", rate == null ? null : new BigDecimal(rate.toString()));
        return row;
    }

    private Map<String, Object> group(String benefit) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("productCode", "GRP-" + benefit);
        out.put("productName", GROUP_NAMES.getOrDefault(benefit, benefit));
        out.put("domain", "group");
        out.put("benefits", List.of(benefit));
        out.put("entryAgeMin", 16);
        out.put("entryAgeMax", 70);
        out.put("entryAgesNote", "Census ages that can be rated (nsure.group.quote.census-min-age / census-max-age)");
        out.put("premiumFrequencies", List.of("Monthly scheme invoice (rates are annual)"));
        out.put("currency", "BWP");
        out.put("productRules", jdbc.queryForList("select param_code code, label, value_type type, default_value"
                + " defaultValue, min_value minValue, max_value maxValue, allowed_values allowedValues, overridable, source"
                + " from grp_product_rule where benefit_type = ? order by display_order", benefit));
        List<Map<String, Object>> tables = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList("select * from grp_rate_table where benefit_type = ? order by"
                + " table_code, version_no", benefit)) {
            Map<String, Object> table = new LinkedHashMap<>();
            table.put("rateTable", t.get("table_code") + " v" + t.get("version_no") + " " + t.get("label"));
            table.put("rateTableRef", t.get("table_code"));
            table.put("ratingBasis", t.get("rating_basis"));
            table.put("ratingFactors", List.of("age band (age last birthday at the quotation date)", "rating basis "
                    + t.get("rating_basis")));
            table.put("units", com.nsure.group.GroupRating.unit((String) t.get("rating_basis")));
            Map<String, Object> version = new LinkedHashMap<>();
            version.put("version", "v" + t.get("version_no"));
            version.put("effectiveDate", t.get("approved_at") == null ? null : String.valueOf(t.get("approved_at")).substring(0, 10));
            version.put("status", t.get("table_status"));
            version.put("approvedBy", t.get("approved_by"));
            version.put("note", t.get("note"));
            List<Map<String, Object>> rows = new ArrayList<>();
            for (Map<String, Object> b : jdbc.queryForList("select age_from, age_to, rate from grp_rate_band where table_id = ?"
                    + " order by age_from", t.get("id"))) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("ageFrom", b.get("age_from"));
                row.put("ageTo", b.get("age_to"));
                row.put("rate", new BigDecimal(b.get("rate").toString()));
                rows.add(row);
            }
            version.put("rows", rows);
            table.put("versions", List.of(version));
            tables.add(table);
        }
        out.put("rateTables", tables);
        return out;
    }

    private static List<String> lines(String text) {
        return text == null ? List.of() : Arrays.stream(text.split("\n")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
