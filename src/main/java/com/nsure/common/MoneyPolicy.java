package com.nsure.common;

import java.math.RoundingMode;
import java.util.Currency;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-DAT-003: the installation's money rules, from configuration. {@code nsure.money.minor-units} (default: the
 * currency's ISO 4217 minor units), {@code nsure.money.rounding-mode} (HALF_UP, HALF_EVEN, HALF_DOWN, UP, DOWN,
 * CEILING or FLOOR; default HALF_UP) and {@code nsure.money.rounding-stage} (LINE or TOTAL; default LINE). Invalid
 * values stop the start-up with the reason rather than rounding money some other way.
 */
@Component
public class MoneyPolicy {

    private static final Set<String> MODES = Set.of("HALF_UP", "HALF_EVEN", "HALF_DOWN", "UP", "DOWN", "CEILING",
            "FLOOR");

    public MoneyPolicy(InsurerCurrency currency,
            @Value("${nsure.money.minor-units:}") String minorUnits,
            @Value("${nsure.money.rounding-mode:HALF_UP}") String roundingMode,
            @Value("${nsure.money.rounding-stage:LINE}") String roundingStage) {
        int minor;
        if (minorUnits == null || minorUnits.isBlank()) {
            int iso;
            try {
                iso = Currency.getInstance(InsurerCurrency.code()).getDefaultFractionDigits();
            } catch (IllegalArgumentException unknown) {
                iso = 2;
            }
            minor = iso < 0 ? 2 : iso;
        } else {
            try {
                minor = Integer.parseInt(minorUnits.trim());
            } catch (NumberFormatException e) {
                throw new IllegalStateException("nsure.money.minor-units '" + minorUnits + "' is not a number.");
            }
        }
        String mode = roundingMode == null ? "HALF_UP" : roundingMode.trim().toUpperCase(Locale.ROOT);
        if (!MODES.contains(mode)) {
            throw new IllegalStateException("nsure.money.rounding-mode '" + roundingMode + "' is not one of " + MODES
                    + ".");
        }
        String stage = roundingStage == null ? "LINE" : roundingStage.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("LINE", "TOTAL").contains(stage)) {
            throw new IllegalStateException("nsure.money.rounding-stage '" + roundingStage + "' must be LINE or TOTAL.");
        }
        Money.configure(minor, RoundingMode.valueOf(mode), Money.Stage.valueOf(stage));
    }
}
