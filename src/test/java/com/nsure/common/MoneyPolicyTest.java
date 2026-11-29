package com.nsure.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** NS-DAT-003: minor units, rounding mode and rounding stage are configuration, applied by {@link Money}. */
class MoneyPolicyTest {

    @AfterEach
    void restoreDefaults() {
        Money.configure(2, RoundingMode.HALF_UP, Money.Stage.LINE);
    }

    @Test
    void theRoundingModeAndMinorUnitsComeFromThePolicy() {
        assertThat(Money.of(new BigDecimal("2.345"))).isEqualByComparingTo("2.35");
        Money.configure(2, RoundingMode.HALF_EVEN, Money.Stage.LINE);
        assertThat(Money.of(new BigDecimal("2.345"))).isEqualByComparingTo("2.34");
        Money.configure(0, RoundingMode.HALF_UP, Money.Stage.LINE);
        assertThat(Money.of(new BigDecimal("1250.50")).toPlainString()).isEqualTo("1251.00");
        assertThat(Money.display(new BigDecimal("1250.50"))).isEqualTo(InsurerCurrency.code() + " 1,251");
    }

    @Test
    void theStageDecidesWhetherLinesOrOnlyTheTotalAreRounded() {
        List<BigDecimal> thirds = List.of(new BigDecimal("33.334"), new BigDecimal("33.334"), new BigDecimal("33.334"));
        // LINE: each line rounded, the total is the rounded lines added.
        assertThat(Money.total(thirds)).isEqualByComparingTo("99.99");
        assertThat(Money.lines(thirds)).allSatisfy(l -> assertThat(l).isEqualByComparingTo("33.33"));
        // TOTAL: only the total is rounded, and the lines still add up to it.
        Money.configure(2, RoundingMode.HALF_UP, Money.Stage.TOTAL);
        assertThat(Money.total(thirds)).isEqualByComparingTo("100.00");
        assertThat(Money.lines(thirds).stream().reduce(BigDecimal.ZERO, BigDecimal::add)).isEqualByComparingTo("100.00");
    }

    @Test
    void aCurrencyWithMoreMinorUnitsThanStorageIsRefused() {
        assertThatThrownBy(() -> Money.configure(3, RoundingMode.HALF_UP, Money.Stage.LINE))
                .hasMessageContaining("stored with 2 decimal places");
        assertThatThrownBy(() -> new MoneyPolicy(null, "2", "SIDEWAYS", "LINE"))
                .hasMessageContaining("rounding-mode");
    }
}
