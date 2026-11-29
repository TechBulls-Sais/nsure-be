package com.nsure.servicing;

import com.nsure.audit.evidence.EvidenceChain;
import com.nsure.portfolio.CustomerAccount;
import com.nsure.portfolio.InsurancePolicy;
import com.nsure.portfolio.PolicyLifeCover;
import com.nsure.portfolio.ReferenceNumbers;
import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL04-001: every insured person is a party. The main life is the policyholder's own party record; a dependant is
 * matched to an existing person by name and date of birth, or a party record is created for them. The relationship to
 * the principal life is dated (from the life's cover start, to its cessation) on the cover row and recorded in the
 * party register (pty_relationship, role INSURED), so the party's own view shows it.
 */
@Service
public class InsuredParties {

    private final EntityManager em;
    private final JdbcTemplate jdbc;
    private final ReferenceNumbers numbers;
    private final EvidenceChain audit;

    public InsuredParties(EntityManager em, JdbcTemplate jdbc, ReferenceNumbers numbers, EvidenceChain audit) {
        this.em = em;
        this.jdbc = jdbc;
        this.numbers = numbers;
        this.audit = audit;
    }

    /** Links a policy life to its party with a dated relationship; a life already linked is left as it is. */
    @Transactional
    public void link(InsurancePolicy policy, PolicyLifeCover life, String actor) {
        if (life.getPolicy() == null) {
            return;
        }
        String party = life.getPartyRef();
        if (party == null) {
            party = life.isMainInsured() ? policy.getCustomerRef() : partyFor(life, actor);
        }
        if (party == null) {
            return;
        }
        LocalDate from = life.getRelationshipFrom() != null ? life.getRelationshipFrom()
                : life.getEffectiveFrom() != null ? life.getEffectiveFrom()
                : policy.getCoverStartDate() != null ? policy.getCoverStartDate() : com.nsure.common.BusinessTime.today();
        String relationship = life.getRelationshipRef();
        if (relationship == null) {
            relationship = nextRelationshipRef();
            LocalDate to = life.isActiveLife() ? null : life.getEffectiveTo();
            String note = (life.isMainInsured() ? "Main life" : life.getLifeType() + " of "
                    + (policy.getCustomerName() == null ? policy.getCustomerRef() : policy.getCustomerName()) + " ("
                    + policy.getCustomerRef() + ")") + " insured on " + policy.getRef() + " (life " + life.getId() + ")";
            jdbc.update("insert into pty_relationship (record_ref, party_ref, role, related_kind, related_ref, authority,"
                    + " valid_from, valid_to, note, created_by, created_at) values (?, ?, 'INSURED', 'POLICY', ?, 'VIEW',"
                    + " ?, ?, ?, ?, ?)", relationship, party, policy.getRef(), from,
                    to != null && to.isBefore(from) ? from : to, clip(note, 300), actor, LocalDateTime.now());
        }
        life.linkParty(party, from, relationship);
        if (!life.isActiveLife() && life.getEffectiveTo() != null) {
            life.endRelationship(life.getEffectiveTo());
        }
    }

    /** The life's cover ended: its relationship ends on the same day, in the register too. */
    @Transactional
    public void ended(PolicyLifeCover life, String actor) {
        if (life.getRelationshipRef() == null || life.getEffectiveTo() == null) {
            return;
        }
        life.endRelationship(life.getEffectiveTo());
        jdbc.update("update pty_relationship set valid_to = ?, ended_by = ?, ended_at = ? where record_ref = ?"
                + " and valid_to is null", life.getEffectiveTo().isBefore(life.getRelationshipFrom())
                        ? life.getRelationshipFrom() : life.getEffectiveTo(), actor, LocalDateTime.now(),
                life.getRelationshipRef());
    }

    /** A cessation reversed by a correction: the relationship is open again. */
    @Transactional
    public void reopened(PolicyLifeCover life, String actor) {
        if (life.getRelationshipRef() != null) {
            jdbc.update("update pty_relationship set valid_to = null, ended_by = null, ended_at = null where"
                    + " record_ref = ?", life.getRelationshipRef());
        }
    }

    /**
     * Backfill (migration of existing data): links every policy life without a party, and records the register
     * relationship of lives linked by the database backfill. Safe to run again: linked lives are skipped.
     */
    @Transactional
    public List<String> backfill(String actor) {
        List<String> linked = new java.util.ArrayList<>();
        for (PolicyLifeCover life : em.createQuery("select l from PolicyLifeCover l where l.policy is not null and"
                + " (l.partyRef is null or l.relationshipRef is null) order by l.id", PolicyLifeCover.class)
                .getResultList()) {
            InsurancePolicy policy = life.getPolicy();
            link(policy, life, actor);
            if (life.getPartyRef() != null) {
                linked.add(policy.getRef() + " · " + life.getFullName() + " → " + life.getPartyRef());
            }
        }
        if (!linked.isEmpty()) {
            audit.record(actor, "Insured lives linked to parties", "Policy", "ALL", linked.size() + " lives linked");
        }
        return linked;
    }

    /** The existing person with the same name and date of birth, or a new party record for the insured life. */
    private String partyFor(PolicyLifeCover life, String actor) {
        List<CustomerAccount> same = em.createQuery("select c from CustomerAccount c where lower(c.name) = :name"
                        + " and c.dateOfBirth = :dob order by c.id", CustomerAccount.class)
                .setParameter("name", life.getFullName().trim().toLowerCase(Locale.ROOT))
                .setParameter("dob", life.getDateOfBirth()).getResultList();
        if (!same.isEmpty()) {
            return same.get(0).getRef();
        }
        String ref = numbers.next("CUS-", 4, () -> numbers.highest("CustomerAccount", "CUS-"));
        // A person known only as an insured life: no contact details or login; KYC is not asked of a dependant.
        jdbc.update("insert into ins_customer (record_ref, name, email, phone, product, policy_count, status, color,"
                + " display_order, kyc_status, party_kind, date_of_birth, row_version) values (?, ?, '', '', '', 0,"
                + " 'Insured life', 'gray', 0, 'NOT_REQUIRED', 'PERSON', ?, 0)", ref, clip(life.getFullName(), 100),
                life.getDateOfBirth());
        audit.record(actor, "Party created for insured life", "Customer", ref, life.getLifeType() + " on "
                + life.getPolicy().getRef());
        return ref;
    }

    private String nextRelationshipRef() {
        Integer n = jdbc.queryForObject("select count(*) from pty_relationship", Integer.class);
        int next = (n == null ? 0 : n) + 1;
        String ref;
        do {
            ref = String.format("REL-%04d", next++);
        } while (jdbc.queryForObject("select count(*) from pty_relationship where record_ref = ?", Integer.class, ref) > 0);
        return ref;
    }

    private static String clip(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
