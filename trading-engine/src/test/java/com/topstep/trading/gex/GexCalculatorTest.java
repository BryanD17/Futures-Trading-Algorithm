package com.topstep.trading.gex;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GexCalculatorTest {
    private static final Instant NOW = Instant.parse("2026-12-22T14:00:00Z");
    private static final Instant EXP = NOW.plus(Duration.ofDays(30));

    private static OptionRow row(boolean call, double strike, double oi) {
        return new OptionRow(call, strike, EXP, oi, 0.2, Double.NaN);
    }

    private static GexCalculator.Levels levels(OptionRow... rows) {
        return GexCalculator.compute(List.of(rows), 100, NOW, 100, 0, 0);
    }

    @Test
    void gammaMatchesHandWorkedValues() {
        // S=49 K=50 r=5% vol=20% T=0.3846: d1=0.0542, phi=0.3984, sd=0.12403 -> 0.0655
        assertThat(GexCalculator.gamma(49, 50, 0.3846, 0.20, 0.05, 0)).isCloseTo(0.0655, within(1e-4));
        // at the money, r=q=0, vol=20%, T=1: d1=0.1, phi(0.1)=0.396953, /(100*0.2)
        assertThat(GexCalculator.gamma(100, 100, 1, 0.20, 0, 0)).isCloseTo(0.01984763, within(1e-7));
        assertThat(GexCalculator.gamma(100, 100, 0, 0.20, 0, 0)).isZero();
        assertThat(GexCalculator.gamma(100, 100, 1, 0, 0, 0)).isZero();
    }

    @Test
    void callsAddPutsSubtractAndTheUnitIsPerOnePercent() {
        OptionRow call = new OptionRow(true, 100, EXP, 10, Double.NaN, 0.02);
        OptionRow put = new OptionRow(false, 100, EXP, 10, Double.NaN, 0.02);
        assertThat(levels(call).netGex()).isCloseTo(0.02 * 10 * 100 * 100 * 100 * 0.01, within(1e-9));
        assertThat(levels(put).netGex()).isEqualTo(-levels(call).netGex());
        assertThat(levels(call, put).netGex()).isZero();
        assertThat(levels(call, put).flip()).isNaN();   // no IV: cannot be re-priced
    }

    @Test
    void wallsAreTheHeaviestStrikesAcrossExpiries() {
        OptionRow later = new OptionRow(true, 105, NOW.plus(Duration.ofDays(60)), 80, 0.2, Double.NaN);
        var l = levels(row(true, 102, 60), row(true, 105, 50), later, row(false, 97, 30), row(false, 95, 100));
        assertThat(l.callWall()).isEqualTo(105);
        assertThat(l.putWall()).isEqualTo(95);
    }

    @Test
    void flipIsWhereNetGammaChangesSign() {
        // equal OI, IV and expiry at 95 and 105 with r=q=0: the crossing is at sqrt(95*105)*exp(-iv^2 T/2)
        double years = 30 / 365.0;
        var l = levels(row(false, 95, 50), row(true, 105, 50));
        assertThat(l.flip()).isCloseTo(Math.sqrt(95 * 105) * Math.exp(-0.04 * years / 2), within(1e-6));
        assertThat(l.netGex()).isPositive();   // spot is above the flip
        assertThat(levels(row(true, 105, 50)).flip()).isNaN();
    }

    @Test
    void expiredEmptyAndBrokenRowsAreIgnored() {
        var l = levels(new OptionRow(true, 100, NOW, 50, 0.2, Double.NaN), row(true, 100, 0), row(true, -1, 5),
                new OptionRow(true, 100, EXP, 50, Double.NaN, Double.NaN));
        assertThat(l.netGex()).isZero();
        assertThat(l.callWall()).isNaN();
        assertThat(l.flip()).isNaN();
    }
}
