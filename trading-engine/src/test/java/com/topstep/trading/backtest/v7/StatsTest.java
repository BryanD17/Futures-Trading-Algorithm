package com.topstep.trading.backtest.v7;

import org.junit.jupiter.api.Test;

import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class StatsTest {

    @Test
    void normalDistribution() {
        assertThat(Stats.cdf(0)).isCloseTo(0.5, within(1e-6));
        assertThat(Stats.cdf(1.959964)).isCloseTo(0.975, within(1e-6));
        assertThat(Stats.quantile(0.975)).isCloseTo(1.959964, within(1e-4));
    }

    @Test
    void tStatOfAKnownSample() {
        assertThat(Stats.tStat(new double[] {1, 2, 3, 4})).isCloseTo(3.872983, within(1e-6));
        assertThat(Stats.sd(new double[] {1, 1, 1})).isNaN();
    }

    @Test
    void tryingMoreVariantsLowersTheDeflatedSharpe() {
        double[] r = IntStream.range(0, 200).mapToDouble(i -> i % 5 < 3 ? 1 : -1).toArray();
        double one = Stats.deflatedSharpe(r, new double[] {0.2}, 1);
        double ten = Stats.deflatedSharpe(r, new double[] {0.2, 0.1}, 10);
        double many = Stats.deflatedSharpe(r, new double[] {0.2, 0.1}, 1000);
        assertThat(one).isGreaterThan(0.99);
        assertThat(ten).isLessThan(one).isGreaterThan(many);
    }

    @Test
    void verdicts() {
        assertThat(Stats.verdict(s(500, 0.2, 0.05, 0.3), s(150, 0.1, 0, 1), 0.97, 249)).as("a good-looking quarter is not evidence")
                .startsWith("NOT ENOUGH DATA");
        assertThat(Stats.verdict(s(99, 0.5, 0.4, 0.6), s(30, 0.5, 0, 1), 1, 750)).startsWith("NOT ENOUGH TRADES");
        assertThat(Stats.verdict(s(500, 0.1, -0.05, 0.2), s(150, 0.1, 0, 1), 1, 750)).startsWith("NO PROVEN EDGE");
        assertThat(Stats.verdict(s(500, 0.2, 0.05, 0.3), s(150, -0.1, 0, 1), 1, 750)).startsWith("NO PROVEN EDGE");
        assertThat(Stats.verdict(s(500, 0.2, 0.05, 0.3), s(150, 0.1, 0, 1), 0.5, 750)).startsWith("NO PROVEN EDGE");
        assertThat(Stats.verdict(s(500, 0.2, 0.05, 0.3), s(150, 0.1, 0, 1), 0.97, 750)).startsWith("EDGE HOLDS");
        assertThat(Stats.verdict(s(500, -0.2, -0.3, -0.1), s(150, 0.1, 0, 1), 0, 750)).startsWith("LOSES MONEY");
    }

    private static Stats.Summary s(int n, double mean, double lo, double hi) {
        return new Stats.Summary(n, 0.5, mean, 0, 1, 0, lo, hi);
    }
}
