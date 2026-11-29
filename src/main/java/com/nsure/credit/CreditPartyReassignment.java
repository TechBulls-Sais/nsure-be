package com.nsure.credit;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: credit life moves its own loans (under their row versions) to the surviving party. */
@Component
public class CreditPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public CreditPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("credit loans", jdbc.update("update crd_loan set customer_ref = ?, row_version = row_version + 1"
                + " where customer_ref = ?", toRef, fromRef));
        return moved;
    }
}
