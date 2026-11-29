package com.nsure.portfolio;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: premium receipts, premium payments and quotes (owned by portfolio) move to the surviving party. */
@Component
public class PortfolioPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public PortfolioPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("receipts", jdbc.update("update ins_receipt set customer_ref = ?, customer_name = ? where customer_ref"
                + " = ?", toRef, toName, fromRef));
        moved.put("premium payments", jdbc.update("update premium_payment set customer_ref = ? where customer_ref = ?",
                toRef, fromRef));
        moved.put("quotes", jdbc.update("update nb_quote set customer_ref = ?, customer_name = ? where customer_ref = ?",
                toRef, toName, fromRef));
        return moved;
    }
}
