package com.topstep.trading.backtest.v7;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;

/** Plain statistics on per-trade R. Fixed seed: the same trades always give the same numbers. */
final class Stats {

    /** Fewer trades than this never get a verdict on the edge. */
    static final int MIN_TRADES = 100;
    /** Less data than about one year of trading days never gets a verdict on the edge, however many trades it holds. */
    static final int MIN_DAYS = 250;
    private static final int RESAMPLES = 10_000;

    private Stats() {}

    /** {@code t} is NaN below 30 trades: a t-value from a handful of trades only misleads. */
    record Summary(int n, double winRate, double meanR, double net, double profitFactor, double t, double ciLow, double ciHigh) {}

    static Summary summary(List<AccountSim.Trade> trades) {
        int n = trades.size();
        double[] r = trades.stream().mapToDouble(AccountSim.Trade::r).toArray();
        double won = 0, lost = 0;
        int wins = 0;
        for (AccountSim.Trade t : trades) {
            if (t.net() > 0) { wins++; won += t.net(); } else { lost -= t.net(); }
        }
        double[] ci = bootstrap(trades);
        return new Summary(n, n == 0 ? Double.NaN : (double) wins / n, mean(r), won - lost,
                lost > 0 ? won / lost : Double.NaN, n < 30 ? Double.NaN : tStat(r), ci[0], ci[1]);
    }

    static double mean(double[] x) {
        double s = 0;
        for (double v : x) s += v;
        return x.length == 0 ? Double.NaN : s / x.length;
    }

    /** Sample standard deviation; NaN below 2 values or when all are equal. */
    static double sd(double[] x) {
        if (x.length < 2) return Double.NaN;
        double m = mean(x), s = 0;
        for (double v : x) s += (v - m) * (v - m);
        double sd = Math.sqrt(s / (x.length - 1));
        return sd > 1e-12 ? sd : Double.NaN;
    }

    static double tStat(double[] x) { return mean(x) / (sd(x) / Math.sqrt(x.length)); }

    /** 95% interval of mean R. Whole trading days are resampled because trades of one day are not independent. */
    static double[] bootstrap(List<AccountSim.Trade> trades) {
        List<double[]> days = new ArrayList<>(); // {sum R, count}
        long last = Long.MIN_VALUE;
        for (AccountSim.Trade t : trades) {
            long d = com.topstep.trading.strategy.TradingSessionCalendar.sessionDate(t.setup().snap.decisionTime()).toEpochDay();
            if (d != last) days.add(new double[2]);
            last = d;
            double[] x = days.get(days.size() - 1);
            x[0] += t.r();
            x[1]++;
        }
        if (days.size() < 5) return new double[] {Double.NaN, Double.NaN};
        SplittableRandom rnd = new SplittableRandom(20261222L);
        List<Double> means = new ArrayList<>(RESAMPLES);
        for (int k = 0; k < RESAMPLES; k++) {
            double sum = 0, n = 0;
            for (int i = 0; i < days.size(); i++) {
                double[] x = days.get(rnd.nextInt(days.size()));
                sum += x[0];
                n += x[1];
            }
            means.add(sum / n);
        }
        Collections.sort(means);
        return new double[] {means.get((int) (0.025 * RESAMPLES)), means.get((int) (0.975 * RESAMPLES) - 1)};
    }

    /**
     * Deflated Sharpe ratio (Bailey and Lopez de Prado 2014): the probability that the true per-trade
     * Sharpe is above the best value {@code trials} worthless variants would show by luck.
     *
     * @param trialSharpes per-trade Sharpe of every variant tried in this run
     * @param trials       variants tried in total, earlier runs included
     */
    static double deflatedSharpe(double[] r, double[] trialSharpes, int trials) {
        int n = r.length;
        double sd = sd(r);
        if (n < 10 || Double.isNaN(sd)) return Double.NaN;
        double m = mean(r), sr = m / sd, s3 = 0, s4 = 0;
        for (double v : r) {
            double z = (v - m) / sd;
            s3 += z * z * z;
            s4 += z * z * z * z;
        }
        double skew = s3 / n, kurt = s4 / n;
        // Variants here share their setups, so their spread understates luck; sampling noise is the lower bound.
        double spread = sd(trialSharpes);
        double noise = 1.0 / Math.sqrt(n - 1.0);
        double sigma = Double.isNaN(spread) ? noise : Math.max(spread, noise);
        double euler = 0.5772156649015329;
        double luck = trials < 2 ? 0 : sigma * ((1 - euler) * quantile(1 - 1.0 / trials) + euler * quantile(1 - 1.0 / (trials * Math.E)));
        double denom = 1 - skew * sr + (kurt - 1) / 4 * sr * sr;
        return denom <= 0 ? Double.NaN : cdf((sr - luck) * Math.sqrt(n - 1.0) / Math.sqrt(denom));
    }

    /** Standard normal CDF (Abramowitz and Stegun 26.2.17, error below 1e-7). */
    static double cdf(double x) {
        double t = 1 / (1 + 0.2316419 * Math.abs(x));
        double tail = Math.exp(-x * x / 2) / Math.sqrt(2 * Math.PI)
                * t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))));
        return x >= 0 ? 1 - tail : tail;
    }

    /** Inverse of {@link #cdf} by bisection. */
    static double quantile(double p) {
        double lo = -10, hi = 10;
        for (int i = 0; i < 80; i++) {
            double mid = (lo + hi) / 2;
            if (cdf(mid) < p) lo = mid; else hi = mid;
        }
        return (lo + hi) / 2;
    }

    /** The rule is fixed here, before any multi-year data has been seen. */
    static String verdict(Summary all, Summary outOfSample, double dsr, int tradingDays) {
        if (tradingDays < MIN_DAYS) {
            return "NOT ENOUGH DATA TO TELL (" + tradingDays + " trading days, at least " + MIN_DAYS + " needed)";
        }
        if (all.n() < MIN_TRADES) {
            return "NOT ENOUGH TRADES TO TELL (" + all.n() + " trades, at least " + MIN_TRADES + " needed)";
        }
        if (all.ciHigh() < 0) return "LOSES MONEY (the whole 95% interval is below zero)";
        if (all.ciLow() > 0 && outOfSample.meanR() > 0 && dsr >= 0.95) {
            return "EDGE HOLDS IN THIS TEST (interval above zero, out-of-sample positive, deflated Sharpe >= 0.95)";
        }
        return "NO PROVEN EDGE (interval includes zero, or out-of-sample is not positive, or deflated Sharpe < 0.95)";
    }
}
