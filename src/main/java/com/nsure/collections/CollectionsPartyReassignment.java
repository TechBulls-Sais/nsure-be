package com.nsure.collections;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: collections moves its own instalments (under their row versions) to the surviving party. */
@Component
public class CollectionsPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public CollectionsPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("instalments", jdbc.update("update bil_instalment set customer_ref = ?, row_version = row_version + 1"
                + " where customer_ref = ?", toRef, fromRef));
        return moved;
    }
}
