package com.nsure.common;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * NS-DAT-003: how money is rounded in this installation, from configuration rather than code.
 *
 * <ul>
 *   <li>{@code nsure.money.minor-units} (default 2): the currency's minor units. Amounts are stored with two decimal
 *       places, so 0, 1 or 2 are accepted (e.g. 0 for a currency without cents).</li>
 *   <li>{@code nsure.money.rounding-mode} (default HALF_UP): HALF_UP, HALF_EVEN (banker's), UP, DOWN, CEILING or
 *       FLOOR.</li>
 *   <li>{@code nsure.money.rounding-stage} (default FINAL): FINAL rounds a calculation once at the end and keeps the
 *       intermediate values at full precision; PER_LINE rounds each premium line before it is added up.</li>
 * </ul>
 *
 * <p>No binary floating point is used: every amount is a {@link BigDecimal}.
 */
@Component
public class MoneyRounding {

    private static volatile int minorUnits = 2;
    private static volatile RoundingMode mode = RoundingMode.HALF_UP;
    private static volatile String stage = "FINAL";

    public MoneyRounding(@Value("${nsure.money.minor-units:2}") int configuredMinorUnits,
            @Value("${nsure.money.rounding-mode:HALF_UP}") String configuredMode,
            @Value("${nsure.money.rounding-stage:FINAL}") String configuredStage) {
        configure(configuredMinorUnits, configuredMode, configuredStage);
    }

    static void configure(int units, String roundingMode, String roundingStage) {
        if (units < 0 || units > 2) {
            throw new IllegalStateException("nsure.money.minor-units must be 0, 1 or 2 (amounts are stored with two"
                    + " decimal places); it is " + units + ".");
        }
        RoundingMode parsed;
        try {
            parsed = RoundingMode.valueOf(roundingMode == null ? "HALF_UP" : roundingMode.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("nsure.money.rounding-mode '" + roundingMode + "' is not a rounding mode.");
        }
        if (parsed == RoundingMode.UNNECESSARY) {
            throw new IllegalStateException("nsure.money.rounding-mode cannot be UNNECESSARY.");
        }
        String st = roundingStage == null ? "FINAL" : roundingStage.trim().toUpperCase(Locale.ROOT);
        if (!st.equals("FINAL") && !st.equals("PER_LINE")) {
            throw new IllegalStateException("nsure.money.rounding-stage must be FINAL or PER_LINE.");
        }
        minorUnits = units;
        mode = parsed;
        stage = st;
    }

    /** The amount rounded to the installation's minor units and rounding mode. */
    public static BigDecimal round(BigDecimal value) {
        return value == null ? null : value.setScale(minorUnits, mode).setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A line of a calculation: rounded now under PER_LINE, kept at full precision under FINAL. */
    public static BigDecimal line(BigDecimal value) {
        return "PER_LINE".equals(stage) ? round(value) : value;
    }

    public static int minorUnits() {
        return minorUnits;
    }

    public static RoundingMode mode() {
        return mode;
    }

    public static String stage() {
        return stage;
    }

    /** What the workspace shows on the configuration page. */
    public static Map<String, Object> describe() {
        return Map.of("currency", InsurerCurrency.code(), "minorUnits", minorUnits, "roundingMode", mode.name(),
                "roundingStage", stage);
    }
}
