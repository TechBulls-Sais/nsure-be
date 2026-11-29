package com.nsure.underwriting;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: underwriting moves its own cases (under their row versions) to the surviving party. */
@Component
public class UnderwritingPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public UnderwritingPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("underwriting cases", jdbc.update("update uw_case set customer_ref = ?, customer_name = ?,"
                + " row_version = row_version + 1 where customer_ref = ?", toRef, toName, fromRef));
        return moved;
    }
}
