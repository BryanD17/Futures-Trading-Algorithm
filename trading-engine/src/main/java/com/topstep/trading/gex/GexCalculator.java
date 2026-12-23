package com.topstep.trading.gex;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.TreeMap;

/**
 * Pure gamma-exposure arithmetic: chain rows in, levels out.
 *
 * <p><b>Dealer-sign convention (an ASSUMPTION, not data):</b> dealers are long every call
 * and short every put, so calls add gamma and puts subtract it. Open interest does not say
 * who holds which side; when customers buy calls the true sign is the opposite.
 *
 * <p>Units: currency of delta hedging per 1% move of the underlying,
 * {@code gamma x OI x multiplier x spot^2 x 0.01}.
 */
public final class GexCalculator {

    private static final double YEAR_SECONDS = 365.0 * 24 * 3600;
    private static final double SCAN_RANGE = 0.15;
    private static final int SCAN_STEPS = 60;

    /** callWall / putWall / flip are NaN when they do not exist in the data. */
    public record Levels(double netGex, double callWall, double putWall, double flip) {}

    private GexCalculator() {}

    /** Black-Scholes gamma (identical for calls and puts). 0 for an expired or degenerate contract. */
    public static double gamma(double spot, double strike, double years, double iv, double rate, double dividendYield) {
        if (!(spot > 0 && strike > 0 && years > 0 && iv > 0)) return 0.0;
        double sd = iv * Math.sqrt(years);
        double d1 = (Math.log(spot / strike) + (rate - dividendYield + iv * iv / 2) * years) / sd;
        return Math.exp(-dividendYield * years - d1 * d1 / 2) / Math.sqrt(2 * Math.PI) / (spot * sd);
    }

    /**
     * Call wall = strike with the most call gamma, put wall = strike with the most put gamma.
     * Flip = the price nearest to spot (within 15%) where net GEX changes sign when every row is
     * re-priced with its own IV held fixed; NaN if there is none or a live row has no IV.
     */
    public static Levels compute(List<OptionRow> rows, double spot, Instant asOf, double multiplier, double rate, double dividendYield) {
        if (!(spot > 0 && multiplier > 0)) throw new IllegalArgumentException("spot and multiplier must be > 0");
        List<OptionRow> live = rows.stream()
                .filter(r -> r.strike() > 0 && r.openInterest() > 0 && years(r, asOf) > 0
                        && (r.iv() > 0 || r.gamma() > 0))
                .toList();
        TreeMap<Double, Double> calls = new TreeMap<>();
        TreeMap<Double, Double> puts = new TreeMap<>();
        double net = 0;
        for (OptionRow r : live) {
            double g = r.gamma() > 0 ? r.gamma() : gamma(spot, r.strike(), years(r, asOf), r.iv(), rate, dividendYield);
            double gex = g * r.openInterest() * multiplier * spot * spot * 0.01;
            net += r.call() ? gex : -gex;
            (r.call() ? calls : puts).merge(r.strike(), gex, Double::sum);
        }
        boolean canReprice = !live.isEmpty() && live.stream().allMatch(r -> r.iv() > 0);
        double flip = canReprice ? flip(live, spot, asOf, rate, dividendYield) : Double.NaN;
        return new Levels(net, peak(calls), peak(puts), flip);
    }

    private static double years(OptionRow r, Instant asOf) {
        return Duration.between(asOf, r.expiry()).toSeconds() / YEAR_SECONDS;
    }

    private static double peak(TreeMap<Double, Double> byStrike) {
        double strike = Double.NaN;
        double best = 0;
        for (var e : byStrike.entrySet()) {
            if (e.getValue() > best) {
                best = e.getValue();
                strike = e.getKey();
            }
        }
        return strike;
    }

    private static double flip(List<OptionRow> rows, double spot, Instant asOf, double rate, double q) {
        double step = spot * SCAN_RANGE / SCAN_STEPS;
        for (int i = 0; i < SCAN_STEPS; i++) {
            double up = crossing(rows, spot + i * step, spot + (i + 1) * step, asOf, rate, q);
            double down = crossing(rows, spot - (i + 1) * step, spot - i * step, asOf, rate, q);
            if (Double.isNaN(up) && Double.isNaN(down)) continue;
            if (Double.isNaN(up)) return down;
            if (Double.isNaN(down)) return up;
            return up - spot <= spot - down ? up : down;
        }
        return Double.NaN;
    }

    private static double crossing(List<OptionRow> rows, double lo, double hi, Instant asOf, double rate, double q) {
        double fLo = netGamma(rows, lo, asOf, rate, q);
        if (fLo * netGamma(rows, hi, asOf, rate, q) >= 0) return Double.NaN;
        for (int i = 0; i < 40; i++) {
            double mid = (lo + hi) / 2;
            double fMid = netGamma(rows, mid, asOf, rate, q);
            if (fLo * fMid <= 0) {
                hi = mid;
            } else {
                lo = mid;
                fLo = fMid;
            }
        }
        return (lo + hi) / 2;
    }

    private static double netGamma(List<OptionRow> rows, double price, Instant asOf, double rate, double q) {
        double net = 0;
        for (OptionRow r : rows) {
            double g = gamma(price, r.strike(), years(r, asOf), r.iv(), rate, q) * r.openInterest();
            net += r.call() ? g : -g;
        }
        return net;
    }
}
