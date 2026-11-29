package com.nsure.common;

import java.util.Map;

/**
 * NS-ARC-002: a party merge moves records through the module that owns them. Each module that keeps a customer
 * reference implements this for its own tables; the party master (SH01) calls every implementation inside the merge's
 * transaction, under its locks on both party records, and never writes another module's tables itself.
 */
public interface PartyReassignment {

    /**
     * Moves every record this module owns from party {@code fromRef} to {@code toRef} (named {@code toName}), bumping
     * row versions where the module keeps them. Returns what moved: a label per kind of record and how many rows.
     */
    Map<String, Integer> reassignParty(String fromRef, String toRef, String toName);
}
