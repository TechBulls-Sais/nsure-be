package com.nsure.group;

import com.nsure.portfolio.GroupScheme;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * NS-MIG-001: loads an in-force member migrated from a legacy system onto an active scheme. The member's cover is
 * worked out by the category's formula on the join date, exactly as a census join would, and cover the legacy system
 * had already underwritten is accepted (recorded as an underwriting decision naming the source). The member's cover
 * history opens on the join date with a MIGRATED change. No business event is published: a migrated member is an
 * opening position, not new cover.
 */
@Component
public class MigratedMembers {

    private final EntityManager em;
    private final GroupRecords records;
    private final CoverHistory cover;

    public MigratedMembers(EntityManager em, GroupRecords records, CoverHistory cover) {
        this.em = em;
        this.records = records;
        this.cover = cover;
    }

    /** The loaded member: its id, status and the cover accepted on it. */
    public record Loaded(Long memberId, String status, BigDecimal acceptedCover) {
    }

    /** Null when the member can be loaded, else why not (for staging). */
    public String problem(String schemeRef, String categoryCode, String memberKey) {
        GroupScheme scheme = em.createQuery("select s from GroupScheme s where s.ref = :ref", GroupScheme.class)
                .setParameter("ref", schemeRef).getResultStream().findFirst().orElse(null);
        if (scheme == null) {
            return "scheme " + schemeRef + " not found";
        }
        if (!"ACTIVE".equals(scheme.getStatus())) {
            return "scheme " + schemeRef + " is " + scheme.getStatus() + ", not active";
        }
        if (category(scheme, categoryCode) == null) {
            return "category " + categoryCode + " not found on scheme " + schemeRef;
        }
        Long taken = em.createQuery("select count(m) from SchemeMember m where m.scheme = :s and m.memberKey = :key",
                Long.class).setParameter("s", scheme).setParameter("key", memberKey).getSingleResult();
        return taken > 0 ? "member " + memberKey + " is already on scheme " + schemeRef : null;
    }

    public Loaded load(String schemeRef, String categoryCode, String memberKey, String firstName, String lastName,
            LocalDate dateOfBirth, BigDecimal salary, LocalDate joinDate, boolean underwritten, String source,
            String batchRef, String actor) {
        GroupScheme scheme = records.lockedScheme(schemeRef);
        BenefitCategory category = category(scheme, categoryCode);
        if (category == null) {
            throw new IllegalArgumentException("Category " + categoryCode + " not found on scheme " + schemeRef);
        }
        SchemeMember member = new SchemeMember(scheme, category, memberKey, firstName, lastName, dateOfBirth, salary,
                joinDate, batchRef);
        em.persist(member);
        if (underwritten && member.getPendingCover().signum() > 0) {
            member.accept(member.getAcceptedCover().add(member.getPendingCover()), "Underwritten in " + source
                    + " before migration (" + batchRef + ")", actor);
        }
        MemberChange change = new MemberChange(member, "MIGRATED", joinDate, null, null, batchRef,
                "Migrated in force from " + source, actor);
        em.persist(change);
        em.flush();
        cover.record(member, joinDate, "MIGRATED", change.getId());
        records.refreshTotals(scheme);
        return new Loaded(member.getId(), member.getStatus(), member.getAcceptedCover());
    }

    private BenefitCategory category(GroupScheme scheme, String code) {
        return em.createQuery("select c from BenefitCategory c where c.scheme = :scheme and c.code = :code",
                        BenefitCategory.class)
                .setParameter("scheme", scheme).setParameter("code", code.trim().toUpperCase(Locale.ROOT))
                .getResultStream().findFirst().orElse(null);
    }
}
