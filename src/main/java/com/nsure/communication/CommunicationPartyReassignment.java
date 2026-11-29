package com.nsure.communication;

import com.nsure.common.PartyReassignment;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** NS-ARC-002: communications moves its own messages, inbound correspondence and channel choices to the surviving party (a channel choice only where the survivor has none for that channel; the survivor's own choice stands). */
@Component
public class CommunicationPartyReassignment implements PartyReassignment {

    private final JdbcTemplate jdbc;

    public CommunicationPartyReassignment(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Map<String, Integer> reassignParty(String fromRef, String toRef, String toName) {
        Map<String, Integer> moved = new LinkedHashMap<>();
        moved.put("messages", jdbc.update("update com_message set customer_ref = ? where customer_ref = ?", toRef,
                fromRef));
        moved.put("inbound messages", jdbc.update("update com_inbound set customer_ref = ? where customer_ref = ?",
                toRef, fromRef));
        moved.put("channel preferences", jdbc.update("update com_preference set customer_ref = ? where customer_ref = ?"
                + " and channel not in (select p.channel from (select channel from com_preference where customer_ref = ?)"
                + " p)", toRef, fromRef, toRef));
        return moved;
    }
}
