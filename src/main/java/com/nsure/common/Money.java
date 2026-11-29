package com.nsure.common;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Money (NS-DAT-003): fixed-precision decimals in the installation currency, never binary floating point.
 *
 * <p>How amounts are rounded is configuration, not code ({@link MoneyPolicy}): the currency's minor units (from ISO
 * 4217, e.g. 2 for BWP, 0 for UGX, overridable), the rounding mode (HALF_UP by default; HALF_EVEN for banker's
 * rounding) and the rounding stage — LINE rounds every calculated line and adds the rounded lines; TOTAL keeps the lines
 * at full precision, rounds only the total and spreads the rounding difference so the lines still add up to it.
 * Amounts are stored with two decimal places, so a currency with more than two minor units is refused at start-up.
 */
public final class Money {

    /** The decimal places amounts are stored with (every money column is decimal(…, 2)). */
    public static final int STORAGE_SCALE = 2;

    /** LINE: round each line; TOTAL: round only the total, spreading the difference over the lines. */
    public enum Stage { LINE, TOTAL }

    private static volatile int minorUnits = 2;
    private static volatile RoundingMode mode = RoundingMode.HALF_UP;
    private static volatile Stage stage = Stage.LINE;

    private Money() {
    }

    /** Applied by {@link MoneyPolicy} at start-up (and by tests that switch the policy). */
    static void configure(int minor, RoundingMode rounding, Stage roundingStage) {
        if (minor < 0 || minor > STORAGE_SCALE) {
            throw new IllegalStateException("The currency has " + minor + " minor units but amounts are stored with "
                    + STORAGE_SCALE + " decimal places; widen the storage scale before using it.");
        }
        minorUnits = minor;
        mode = rounding;
        stage = roundingStage;
    }

    public static int minorUnits() {
        return minorUnits;
    }

    public static RoundingMode roundingMode() {
        return mode;
    }

    public static Stage stage() {
        return stage;
    }

    /** The policy in force, for the workspace and the configuration endpoint. */
    public static Map<String, Object> policy() {
        return Map.of("currency", InsurerCurrency.code(), "minorUnits", minorUnits, "roundingMode", mode.name(),
                "roundingStage", stage.name(), "storageScale", STORAGE_SCALE);
    }

    public static String text(BigDecimal value) {
        if (value == null) {
            return "?";
        }
        BigDecimal cents = value.setScale(minorUnits, mode);
        return cents.remainder(BigDecimal.ONE).signum() == 0
                ? cents.setScale(0, RoundingMode.UNNECESSARY).toPlainString()
                : cents.toPlainString();
    }

    /**
     * The amount as the workspace shows money (NS-UX-003): the currency, thousands separators, and minor units only
     * when there are any, e.g. "BWP 350,000" or "BWP 4,500.50". Messages people read use this; {@link #text} is for
     * identifiers and logs that predate it.
     */
    public static String display(BigDecimal value) {
        if (value == null) {
            return InsurerCurrency.code() + " ?";
        }
        BigDecimal cents = value.setScale(minorUnits, mode);
        boolean whole = cents.remainder(BigDecimal.ONE).signum() == 0;
        String pattern = whole || minorUnits == 0 ? "#,##0" : "#,##0." + "0".repeat(minorUnits);
        java.text.DecimalFormat format = new java.text.DecimalFormat(pattern,
                java.text.DecimalFormatSymbols.getInstance(Locale.ENGLISH));
        return InsurerCurrency.code() + " " + format.format(cents);
    }

    /** The amount as stored: rounded to the currency's minor units with the configured mode, two decimal places. */
    public static BigDecimal of(BigDecimal value) {
        return value == null ? null : value.setScale(minorUnits, mode).setScale(STORAGE_SCALE, RoundingMode.UNNECESSARY);
    }

    public static BigDecimal of(long whole) {
        return BigDecimal.valueOf(whole).setScale(STORAGE_SCALE, RoundingMode.UNNECESSARY);
    }

    /** The total of calculated lines at the configured stage: the rounded lines added (LINE) or the sum rounded (TOTAL). */
    public static BigDecimal total(List<BigDecimal> lines) {
        if (stage == Stage.TOTAL) {
            return of(lines.stream().reduce(BigDecimal.ZERO, BigDecimal::add));
        }
        return lines.stream().map(Money::of).reduce(of(0), BigDecimal::add);
    }

    /**
     * The calculated lines as stored amounts at the configured stage. LINE: each rounded on its own. TOTAL: each
     * rounded, then the difference to the rounded total is put on the largest line, so the lines add up to
     * {@link #total}.
     */
    public static List<BigDecimal> lines(List<BigDecimal> lines) {
        List<BigDecimal> out = new ArrayList<>(lines.stream().map(Money::of).toList());
        if (stage == Stage.TOTAL && !out.isEmpty()) {
            BigDecimal difference = total(lines).subtract(out.stream().reduce(of(0), BigDecimal::add));
            if (difference.signum() != 0) {
                int largest = 0;
                for (int i = 1; i < lines.size(); i++) {
                    if (lines.get(i).abs().compareTo(lines.get(largest).abs()) > 0) {
                        largest = i;
                    }
                }
                out.set(largest, out.get(largest).add(difference));
            }
        }
        return out;
    }
}
