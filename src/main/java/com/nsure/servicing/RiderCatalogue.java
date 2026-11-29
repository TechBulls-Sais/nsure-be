package com.nsure.servicing;

import com.fasterxml.jackson.databind.JsonNode;
import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.common.Money;
import com.nsure.security.domain.AppUser;
import com.nsure.security.service.PlatformSecurityContext;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL03-002: the riders a product defines and how their premium is rated. A rider can only be added to a policy of
 * a product that defines it, within its cover range and entry age, at the premium its rate gives: FLAT (a set monthly
 * premium) or PER_MILLE (rider cover / 1,000 x the monthly rate for the main life's age band). Nobody keys a premium in.
 */
@Service
public class RiderCatalogue {

    static final String FLAT = "FLAT";
    static final String PER_MILLE = "PER_MILLE";
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);

    @Entity(name = "ProductRider")
    @Table(name = "prd_rider")
    public static class ProductRider {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(nullable = false, length = 60)
        String product;
        @Column(name = "rider_code", nullable = false, length = 40)
        String code;
        @Column(nullable = false, length = 120)
        String name;
        @Column(length = 500)
        String description;
        @Column(name = "rate_basis", nullable = false, length = 20)
        String rateBasis;
        @Column(name = "flat_premium", precision = 12, scale = 2)
        BigDecimal flatPremium;
        @Column(name = "min_cover", precision = 19, scale = 2)
        BigDecimal minCover;
        @Column(name = "max_cover", precision = 19, scale = 2)
        BigDecimal maxCover;
        @Column(name = "default_cover", precision = 19, scale = 2)
        BigDecimal defaultCover;
        @Column(name = "max_entry_age")
        Integer maxEntryAge;
        @Column(length = 1000)
        String wording;
        @Column(nullable = false)
        boolean active;
        @Column(name = "updated_by", length = 100)
        String updatedBy;
        @Column(name = "updated_at")
        LocalDateTime updatedAt;
    }

    @Entity(name = "ProductRiderRate")
    @Table(name = "prd_rider_rate")
    public static class ProductRiderRate {
        @Id
        @GeneratedValue(strategy = GenerationType.IDENTITY)
        Long id;
        @Column(name = "rider_id", nullable = false)
        Long riderId;
        @Column(name = "age_from", nullable = false)
        int ageFrom;
        @Column(name = "age_to", nullable = false)
        int ageTo;
        @Column(name = "rate_per_mille", nullable = false, precision = 10, scale = 4)
        BigDecimal ratePerMille;
    }

    public record RateBand(int ageFrom, int ageTo, BigDecimal ratePerMille) {
    }

    public record RiderView(Long id, String product, String code, String name, String description, String rateBasis,
            BigDecimal flatPremium, BigDecimal minCover, BigDecimal maxCover, BigDecimal defaultCover,
            Integer maxEntryAge, String wording, boolean active, List<RateBand> rates, String updatedBy,
            LocalDateTime updatedAt) {
    }

    /** A rated rider: its cover, its monthly premium and how that premium was worked out. */
    public record Rated(String code, String name, BigDecimal cover, BigDecimal monthlyPremium, String basis) {
    }

    private final EntityManager em;
    private final PlatformSecurityContext security;
    private final EvidenceChain audit;

    public RiderCatalogue(EntityManager em, PlatformSecurityContext security, EvidenceChain audit) {
        this.em = em;
        this.security = security;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<RiderView> riders(String product) {
        security.authenticatedUser().validateHasPermissionTo("READ_SERVICING");
        return definitions(product, false).stream().map(this::view).toList();
    }

    /** The active riders of a product, for the endorsement screen and the underwriting benefit list. */
    @Transactional(readOnly = true)
    public List<RiderView> offered(String product) {
        return definitions(product, true).stream().map(this::view).toList();
    }

    /**
     * {product, riderCode, name, description?, rateBasis FLAT|PER_MILLE, flatPremium?, minCover?, maxCover?,
     * defaultCover?, maxEntryAge?, wording?, active?, rates?: [{ageFrom, ageTo, ratePerMille}]}: adds or changes a
     * product's rider definition (MANAGE_BENEFIT_RULE). Riders already on policies keep the premium they were rated at.
     */
    @Transactional
    public RiderView save(JsonNode body) {
        AppUser user = security.authenticatedUser();
        user.validateHasPermissionTo("MANAGE_BENEFIT_RULE");
        String product = text(body, "product", true);
        if (em.createQuery("select count(p) from InsuranceProduct p where p.name = :name", Long.class)
                .setParameter("name", product).getSingleResult() == 0) {
            throw new IllegalArgumentException(product + " is not a product.");
        }
        String code = text(body, "riderCode", true).toUpperCase(Locale.ROOT);
        if (!code.matches("[A-Z0-9_]{2,40}")) {
            throw new IllegalArgumentException("A rider code is 2–40 letters, digits or underscores.");
        }
        ProductRider r = definitions(product, false).stream().filter(d -> d.code.equals(code)).findFirst()
                .orElseGet(ProductRider::new);
        r.product = product;
        r.code = code;
        r.name = clip(text(body, "name", true), 120);
        r.description = clip(text(body, "description", false), 500);
        r.rateBasis = text(body, "rateBasis", true).toUpperCase(Locale.ROOT);
        if (!Set.of(FLAT, PER_MILLE).contains(r.rateBasis)) {
            throw new IllegalArgumentException("rateBasis must be FLAT or PER_MILLE.");
        }
        r.flatPremium = money(body, "flatPremium");
        r.minCover = money(body, "minCover");
        r.maxCover = money(body, "maxCover");
        r.defaultCover = money(body, "defaultCover");
        r.maxEntryAge = body.hasNonNull("maxEntryAge") && !body.get("maxEntryAge").asText().isBlank()
                ? body.get("maxEntryAge").asInt() : null;
        r.wording = clip(text(body, "wording", false), 1000);
        r.active = !body.has("active") || body.path("active").asBoolean(true);
        if (FLAT.equals(r.rateBasis) && (r.flatPremium == null || r.flatPremium.signum() <= 0)) {
            throw new IllegalArgumentException("A flat-rated rider needs its monthly premium.");
        }
        if (r.minCover != null && r.maxCover != null && r.minCover.compareTo(r.maxCover) > 0) {
            throw new IllegalArgumentException("The minimum cover is above the maximum.");
        }
        List<RateBand> bands = new ArrayList<>();
        if (body.has("rates") && body.get("rates").isArray()) {
            for (JsonNode b : body.get("rates")) {
                int from = b.path("ageFrom").asInt(-1);
                int to = b.path("ageTo").asInt(-1);
                BigDecimal rate;
                try {
                    rate = new BigDecimal(b.path("ratePerMille").asText()).setScale(4, RoundingMode.HALF_UP);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Each rate band needs a rate per 1,000 of cover.");
                }
                if (from < 0 || to < from || to > 120 || rate.signum() <= 0) {
                    throw new IllegalArgumentException("Each rate band needs ages 0–120 (from ≤ to) and a rate above zero.");
                }
                for (RateBand other : bands) {
                    if (from <= other.ageTo() && other.ageFrom() <= to) {
                        throw new IllegalArgumentException("Rate bands " + other.ageFrom() + "–" + other.ageTo() + " and "
                                + from + "–" + to + " overlap.");
                    }
                }
                bands.add(new RateBand(from, to, rate));
            }
        }
        if (PER_MILLE.equals(r.rateBasis) && bands.isEmpty() && (r.id == null || rates(r.id).isEmpty())) {
            throw new IllegalArgumentException("A rider rated per 1,000 of cover needs its rate bands by age.");
        }
        r.updatedBy = user.getUsername();
        r.updatedAt = LocalDateTime.now();
        em.persist(r);
        em.flush();
        if (!bands.isEmpty()) {
            em.createQuery("delete from ProductRiderRate x where x.riderId = :id").setParameter("id", r.id)
                    .executeUpdate();
            for (RateBand b : bands) {
                ProductRiderRate row = new ProductRiderRate();
                row.riderId = r.id;
                row.ageFrom = b.ageFrom();
                row.ageTo = b.ageTo();
                row.ratePerMille = b.ratePerMille();
                em.persist(row);
            }
            em.flush();
        }
        audit.record(user.getUsername(), "Rider definition saved", "Product", product, code + " " + r.rateBasis
                + (r.active ? "" : " (inactive)"));
        return view(r);
    }

    /**
     * NS-IL03-002: the premium of rider {@code code} on a {@code product} policy for {@code cover} (null takes the
     * rider's default) and a main life aged {@code age}. Refused when the product does not define the rider, or the
     * cover or age is outside it.
     */
    @Transactional(readOnly = true)
    public Rated rate(String product, String code, BigDecimal cover, Integer age) {
        ProductRider r = definitions(product, true).stream().filter(d -> d.code.equalsIgnoreCase(code)).findFirst()
                .orElseThrow(() -> {
                    List<String> offered = definitions(product, true).stream().map(d -> d.code).toList();
                    return new IllegalArgumentException(product + " does not offer a " + code.toUpperCase(Locale.ROOT)
                            + " rider." + (offered.isEmpty() ? " It defines no riders."
                                    : " Its riders are " + String.join(", ", offered) + "."));
                });
        BigDecimal amount = cover == null ? r.defaultCover : Money.of(cover);
        if (r.maxEntryAge != null && age != null && age > r.maxEntryAge) {
            throw new IllegalArgumentException("The " + r.name + " rider is added only up to age " + r.maxEntryAge
                    + "; the main life is " + age + ".");
        }
        if (FLAT.equals(r.rateBasis)) {
            if (cover != null && r.defaultCover != null && amount.compareTo(r.defaultCover) != 0) {
                throw new IllegalArgumentException("The " + r.name + " rider has a set cover of "
                        + Money.text(r.defaultCover) + ".");
            }
            return new Rated(r.code, r.name, r.defaultCover, Money.of(r.flatPremium), "Flat premium of "
                    + Money.text(r.flatPremium) + " a month (" + r.product + " rider " + r.code + ")");
        }
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("Give the cover for the " + r.name + " rider.");
        }
        if ((r.minCover != null && amount.compareTo(r.minCover) < 0)
                || (r.maxCover != null && amount.compareTo(r.maxCover) > 0)) {
            throw new IllegalArgumentException("The " + r.name + " rider covers "
                    + (r.minCover == null ? "up to" : Money.text(r.minCover) + " to") + " "
                    + (r.maxCover == null ? "any amount" : Money.text(r.maxCover)) + ".");
        }
        if (age == null) {
            throw new IllegalArgumentException("The main life's date of birth is needed to rate the " + r.name
                    + " rider.");
        }
        ProductRiderRate band = rates(r.id).stream().filter(b -> b.ageFrom <= age && age <= b.ageTo).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("The " + r.name + " rider has no rate for age " + age
                        + "."));
        BigDecimal premium = amount.multiply(band.ratePerMille).divide(THOUSAND, 2, RoundingMode.HALF_UP);
        return new Rated(r.code, r.name, amount, premium, Money.text(amount) + " / 1,000 x "
                + band.ratePerMille.stripTrailingZeros().toPlainString() + " a month (age " + age + ", band "
                + band.ageFrom + "–" + band.ageTo + ")");
    }

    /** The rider's name and wording, or null when the product does not define it. */
    @Transactional(readOnly = true)
    public String nameOf(String product, String code) {
        return definitions(product, false).stream().filter(d -> d.code.equalsIgnoreCase(code)).map(d -> d.name)
                .findFirst().orElse(null);
    }

    private List<ProductRider> definitions(String product, boolean activeOnly) {
        return em.createQuery("select r from ProductRider r where r.product = :p order by r.code", ProductRider.class)
                .setParameter("p", product).getResultList().stream().filter(r -> !activeOnly || r.active).toList();
    }

    private List<ProductRiderRate> rates(Long riderId) {
        return em.createQuery("select b from ProductRiderRate b where b.riderId = :id order by b.ageFrom",
                ProductRiderRate.class).setParameter("id", riderId).getResultList();
    }

    private RiderView view(ProductRider r) {
        return new RiderView(r.id, r.product, r.code, r.name, r.description, r.rateBasis, r.flatPremium, r.minCover,
                r.maxCover, r.defaultCover, r.maxEntryAge, r.wording, r.active,
                r.id == null ? List.of() : rates(r.id).stream()
                        .map(b -> new RateBand(b.ageFrom, b.ageTo, b.ratePerMille)).toList(),
                r.updatedBy, r.updatedAt);
    }

    private static BigDecimal money(JsonNode body, String field) {
        if (!body.hasNonNull(field) || body.get(field).asText().isBlank()) {
            return null;
        }
        try {
            BigDecimal value = Money.of(new BigDecimal(body.get(field).asText().trim()));
            if (value.signum() < 0) {
                throw new IllegalArgumentException(field + " cannot be negative.");
            }
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(field + " must be an amount.");
        }
    }

    private static String text(JsonNode body, String field, boolean required) {
        String value = body == null || !body.hasNonNull(field) ? null : body.get(field).asText().trim();
        if (value == null || value.isEmpty()) {
            if (required) {
                throw new IllegalArgumentException("Enter " + field + ".");
            }
            return null;
        }
        return value;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
