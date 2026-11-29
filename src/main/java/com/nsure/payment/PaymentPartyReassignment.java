package com.nsure.payment;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: the payment module moves its own payment transactions to the surviving party. */
@Component
public class PaymentPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public PaymentPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("payment transactions", jdbc.update("update payment_transaction set customer_ref = ? where"
                + " customer_ref = ?", toRef, fromRef));
        return moved;
    }
}
