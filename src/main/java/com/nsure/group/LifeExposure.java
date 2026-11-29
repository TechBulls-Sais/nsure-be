package com.nsure.group;

import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyWorkflow;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Aggregate exposure of one life (NS-GL03-002): the member's cover on every benefit of this scheme, the same person's
 * cover on other group schemes and their individual policies in force. The same person is found by the party the
 * census resolved the member to (party reference, else the same national id), never by name and date of birth. A
 * member not resolved to a party has no exposure elsewhere that can be proven, and the result says so.
 *
 * <p>Death exposure elsewhere (other schemes' life cover, accepted and pending, and individual policies' sums assured)
 * reduces the free cover a new entrant or salary increase may have: free cover is what is left of the category's
 * free-cover limit after it. The underwriting authority check uses the whole aggregate. Runs in the caller's
 * transaction.
 */
@Component
class LifeExposure {

    private final EntityManager em;
    private final BenefitBreakdown breakdown;
    /** Individual products that carry no life sum assured (hospital cash pays a daily amount); demo default (D06). */
    private final java.util.Set<String> excludedProducts;

    LifeExposure(EntityManager em, BenefitBreakdown breakdown,
            @org.springframework.beans.factory.annotation.Value(
                    "${nsure.group.underwriting.exposure-excluded-products:Care Cash}") List<String> excludedProducts) {
        this.em = em;
        this.breakdown = breakdown;
        this.excludedProducts = new java.util.HashSet<>(excludedProducts);
    }

    /** One line of exposure: where, which benefit, cover in force and cover pending. */
    record Item(String source, String ref, String benefit, BigDecimal accepted, BigDecimal pending) {
        BigDecimal total() {
            return accepted.add(pending);
        }
    }

    /**
     * The life's exposure. {@code elsewhereDeath}: other schemes' life cover and individual policies (what free cover
     * is measured against); {@code elsewhere}: everything outside this member's own episode; {@code total}: all of it.
     */
    record Exposure(boolean identified, String matchedOn, List<Item> items, BigDecimal elsewhereDeath,
            BigDecimal elsewhere, BigDecimal total) {

        Map<String, Object> view() {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("identified", identified);
            v.put("matchedOn", matchedOn);
            v.put("items", items.stream().map(i -> {
                Map<String, Object> x = new LinkedHashMap<>();
                x.put("source", i.source());
                x.put("ref", i.ref());
                x.put("benefit", i.benefit());
                x.put("acceptedCover", i.accepted());
                x.put("pendingCover", i.pending());
                return x;
            }).toList());
            v.put("deathExposureElsewhere", elsewhereDeath);
            v.put("exposureElsewhere", elsewhere);
            v.put("aggregateExposure", total);
            return v;
        }
    }

    Exposure of(SchemeMember m) {
        List<Item> items = new ArrayList<>();
        // This member, every benefit of the category: life cover as accepted and pending, other lump sums from the
        // scheme's benefit definitions.
        items.add(new Item("THIS_SCHEME", m.getScheme().getRef() + "/" + m.getMemberKey(), "GLA", m.getAcceptedCover(),
                m.getPendingCover()));
        items.addAll(otherBenefits(m, "THIS_SCHEME"));
        BigDecimal elsewhereDeath = BigDecimal.ZERO;
        BigDecimal elsewhere = items.stream().skip(1).map(Item::total).reduce(BigDecimal.ZERO, BigDecimal::add);
        String party = m.getPartyRef();
        String nationalId = m.getNationalId();
        boolean identified = party != null || nationalId != null;
        if (identified) {
            var query = em.createQuery("select x from SchemeMember x join fetch x.scheme join fetch x.category"
                            + " where x.id <> :id and x.scheme <> :s and x.status in :on and ("
                            + (party != null ? "x.partyRef = :party" : "1 = 0")
                            + (nationalId != null ? " or x.nationalId = :nid" : "") + ")", SchemeMember.class)
                    .setParameter("id", m.getId() == null ? -1L : m.getId()).setParameter("s", m.getScheme())
                    .setParameter("on", SchemeMember.ON_COVER);
            if (party != null) {
                query.setParameter("party", party);
            }
            if (nationalId != null) {
                query.setParameter("nid", nationalId);
            }
            List<SchemeMember> others = query.getResultList();
            for (SchemeMember o : others) {
                Item life = new Item("GROUP_SCHEME", o.getScheme().getRef() + "/" + o.getMemberKey(), "GLA",
                        o.getAcceptedCover(), o.getPendingCover());
                items.add(life);
                elsewhereDeath = elsewhereDeath.add(life.total());
                elsewhere = elsewhere.add(life.total());
                for (Item i : otherBenefits(o, "GROUP_SCHEME")) {
                    items.add(i);
                    elsewhere = elsewhere.add(i.total());
                }
            }
            if (party != null) {
                for (InsurancePolicy p : em.createQuery("select p from InsurancePolicy p where p.customerRef = :c"
                        + " and p.status in :inForce", InsurancePolicy.class).setParameter("c", party)
                        .setParameter("inForce", PolicyWorkflow.IN_FORCE).getResultList()) {
                    if (excludedProducts.contains(p.getProduct())) {
                        continue;
                    }
                    Item i = new Item("INDIVIDUAL_POLICY", p.getRef(), p.getProduct(), p.getAmount(), BigDecimal.ZERO);
                    items.add(i);
                    elsewhereDeath = elsewhereDeath.add(i.total());
                    elsewhere = elsewhere.add(i.total());
                }
            }
        }
        BigDecimal total = items.stream().map(Item::total).reduce(BigDecimal.ZERO, BigDecimal::add);
        return new Exposure(identified, party != null ? "party " + party : nationalId != null ? "national id" : null,
                items, elsewhereDeath.setScale(2), elsewhere.setScale(2), total.setScale(2));
    }

    /** The member's lump-sum benefits other than life cover (disability, critical illness, family member amount). */
    private List<Item> otherBenefits(SchemeMember m, String source) {
        BenefitBreakdown.Scheme scheme = breakdown.forScheme(m.getScheme());
        List<Item> out = new ArrayList<>();
        for (String type : scheme.benefits(m.getCategory().getCode(), com.nsure.common.BusinessTime.today())) {
            if ("GLA".equals(type) || "INCOME_PROTECTION".equals(type)) {
                continue;
            }
            BigDecimal sa = scheme.sumAssured(type, m, m.getAcceptedCover());
            if (sa != null && sa.signum() > 0) {
                out.add(new Item(source, m.getScheme().getRef() + "/" + m.getMemberKey(), type,
                        sa.setScale(2, java.math.RoundingMode.HALF_UP), BigDecimal.ZERO));
            }
        }
        return out;
    }
}
