package com.nsure.portfolio;

import jakarta.persistence.EntityManager;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * NS-IL03-001/006: cover episodes. Opening cover starts an IN_COVER episode; cover ending closes it. Cover lapsing
 * (grace over unpaid, or a reversed receipt) closes it and opens a NO_COVER episode; reinstatement closes that and
 * opens a new IN_COVER episode. Termination closes whatever is open. The policy's own status remains the contract
 * status.
 */
@Service
public class CoverEpisodes {

    private final EntityManager em;

    public CoverEpisodes(EntityManager em) {
        this.em = em;
    }

    @Transactional
    public void opened(InsurancePolicy policy, String reason) {
        if (open(policy.getRef()) != null) {
            return;
        }
        LocalDate on = policy.getCoverStartDate() == null ? com.nsure.common.BusinessTime.today()
                : policy.getCoverStartDate();
        em.persist(new CoverEpisode(policy.getRef(), CoverEpisode.IN_COVER, policy.getStatus(), on, reason));
    }

    /** Closes the open episode the day before {@code on}. */
    @Transactional
    public void closed(InsurancePolicy policy, LocalDate on, String reason) {
        CoverEpisode episode = open(policy.getRef());
        if (episode == null) {
            return;
        }
        LocalDate end = on == null ? com.nsure.common.BusinessTime.today() : on;
        if (episode.getStartedOn() != null && end.isBefore(episode.getStartedOn())) {
            end = episode.getStartedOn();
        }
        episode.end(end, reason);
    }

    /** Cover lapsed: the IN_COVER episode ends on the last covered day and a NO_COVER episode starts the day after. */
    @Transactional
    public void lapsed(InsurancePolicy policy, LocalDate lastCoveredDay, String reason) {
        CoverEpisode episode = open(policy.getRef());
        if (episode != null && !CoverEpisode.IN_COVER.equals(episode.getCoverStatus())) {
            return;
        }
        LocalDate last = lastCoveredDay == null ? com.nsure.common.BusinessTime.today() : lastCoveredDay;
        if (episode != null) {
            episode.end(episode.getStartedOn() != null && last.isBefore(episode.getStartedOn())
                    ? episode.getStartedOn() : last, reason);
        }
        em.persist(new CoverEpisode(policy.getRef(), CoverEpisode.NO_COVER, policy.getStatus(), last.plusDays(1),
                reason));
        em.flush();
    }

    /** Cover reinstated on {@code on}: the NO_COVER episode ends the day before and a new IN_COVER episode opens. */
    @Transactional
    public void reinstated(InsurancePolicy policy, LocalDate on, String reason) {
        CoverEpisode episode = open(policy.getRef());
        if (episode != null && CoverEpisode.IN_COVER.equals(episode.getCoverStatus())) {
            return;
        }
        LocalDate day = on == null ? com.nsure.common.BusinessTime.today() : on;
        if (episode != null) {
            LocalDate end = day.minusDays(1);
            episode.end(episode.getStartedOn() != null && end.isBefore(episode.getStartedOn())
                    ? episode.getStartedOn() : end, reason);
        }
        em.persist(new CoverEpisode(policy.getRef(), CoverEpisode.IN_COVER, policy.getStatus(), day, reason));
        em.flush();
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> episodes(String policyRef) {
        return em.createQuery("select e from CoverEpisode e where e.policyRef = :ref order by e.startedOn, e.id",
                        CoverEpisode.class)
                .setParameter("ref", policyRef)
                .getResultList()
                .stream()
                .map(e -> {
                    Map<String, Object> v = new LinkedHashMap<>();
                    v.put("coverStatus", e.getCoverStatus());
                    v.put("contractStatus", e.getContractStatus());
                    v.put("startedOn", e.getStartedOn());
                    v.put("endedOn", e.getEndedOn());
                    v.put("reason", e.getReason());
                    return v;
                })
                .toList();
    }

    private CoverEpisode open(String policyRef) {
        return em.createQuery("select e from CoverEpisode e where e.policyRef = :ref and e.endedOn is null"
                        + " order by e.id desc", CoverEpisode.class)
                .setParameter("ref", policyRef)
                .setMaxResults(1)
                .getResultStream()
                .findFirst()
                .orElse(null);
    }
}
