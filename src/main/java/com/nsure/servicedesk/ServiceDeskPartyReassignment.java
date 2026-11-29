package com.nsure.servicedesk;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: the service desk moves its own cases to the surviving party. */
@Component
public class ServiceDeskPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public ServiceDeskPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("service cases", jdbc.update("update svc_case set customer_ref = ?, customer_name = ? where"
                + " customer_ref = ?", toRef, toName, fromRef));
        return moved;
    }
}
