package com.nsure.distribution;

import java.math.BigDecimal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-SH06-004: the maximum permitted total commission on a premium, as a percentage of it: the writing intermediary's
 * rate (or the weighted rates of a split) plus every override paid up the hierarchy. DEMO DEFAULTS standing in for the
 * contractual and regulatory maxima of decision D08: initial 35%, renewal 15%.
 */
@Component
public class CommissionCaps {

    private final BigDecimal maxInitial;
    private final BigDecimal maxRenewal;

    public CommissionCaps(@Value("${nsure.distribution.max-initial-percent:35}") BigDecimal maxInitial,
            @Value("${nsure.distribution.max-renewal-percent:15}") BigDecimal maxRenewal) {
        this.maxInitial = maxInitial;
        this.maxRenewal = maxRenewal;
    }

    public BigDecimal max(String basis) {
        return Commission.INITIAL.equals(basis) ? maxInitial : maxRenewal;
    }

    void requireWithin(String product, String basis, BigDecimal rate, String what) {
        if (rate.compareTo(max(basis)) > 0) {
            throw new IllegalArgumentException("For " + product + ", " + what + " of " + rate.toPlainString()
                    + "% is above the maximum permitted total of " + max(basis).toPlainString() + "% ("
                    + basis.toLowerCase(java.util.Locale.ROOT) + " commission, demo maximum awaiting D08).");
        }
    }
}
