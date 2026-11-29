package com.nsure.common;

import com.nsure.common.exception.ConflictException;
import java.time.LocalDate;
import java.util.Collection;

/**
 * NS-DAT-002: the one pattern for versioned data. A version applies from {@code effective_from} (inclusive) to
 * {@code effective_to} (inclusive; open when null) — the business dates the terms apply — and is kept with when it
 * was recorded ({@code recorded_at} / {@code created_at}), which is never used to decide what applied. Versions of
 * one thing never overlap: a new version closes the one before it the day before it starts, and a version that would
 * start inside an earlier version's period without closing it is refused.
 */
public final class EffectivePeriods {

    private EffectivePeriods() {
    }

    /** One version's business-date period; {@code to} is the last day it applies, or null when open. */
    public record Period(String label, LocalDate from, LocalDate to) {

        public boolean overlaps(Period other) {
            LocalDate end = to == null ? LocalDate.MAX : to;
            LocalDate otherEnd = other.to == null ? LocalDate.MAX : other.to;
            return !from.isAfter(otherEnd) && !other.from.isAfter(end) && !isEmpty() && !other.isEmpty();
        }

        /** A version replaced on the day it started applies on no day at all. */
        public boolean isEmpty() {
            return to != null && to.isBefore(from);
        }

        public boolean contains(LocalDate day) {
            return !isEmpty() && !day.isBefore(from) && (to == null || !day.isAfter(to));
        }
    }

    /** Refuses (409) a candidate period that overlaps one already in force or scheduled. */
    public static void requireNoOverlap(String what, Collection<Period> existing, Period candidate) {
        for (Period p : existing) {
            if (p.overlaps(candidate)) {
                throw new ConflictException(what + " " + candidate.label() + " (from " + candidate.from()
                        + (candidate.to() == null ? "" : " to " + candidate.to()) + ") overlaps " + p.label() + " (from "
                        + p.from() + (p.to() == null ? ", open" : " to " + p.to()) + "). Versions never overlap: start"
                        + " the new version after the one it replaces, which then ends the day before.");
            }
        }
    }
}
