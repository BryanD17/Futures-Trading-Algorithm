package com.topstep.trading.entry;

import com.topstep.trading.domain.OrderSide;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits one entry into up to three resting limits across the PD array, kept
 * inside the OTE band. Rung 0 is the price the market reaches FIRST (highest for a
 * long, lowest for a short). Pure arithmetic: live, backtest and the Pine port all
 * have to agree with this class.
 *
 * <p>Risk: with ONE shared stop, the summed risk of all rungs is &lt;= the budget.
 * When the requested size does not fit, contracts are removed from the most
 * expensive rung first until it does, never below one contract if one fits.
 */
public final class EntryLadder {

    private EntryLadder() {}

    /** One resting limit. */
    public record Rung(double price, int quantity) {}

    /**
     * @param line        the core entry (OB midpoint / gap edge); always one of the prices
     * @param weights     contracts per rung as proportions, rung 0 first, e.g. {3,2,1}
     * @param tickValue   $ per tick per contract
     * @param riskBudget  $ for the whole ladder
     * @return rungs in fill order, merged when two prices round to the same tick; empty = nothing fits
     */
    public static List<Rung> plan(OrderSide side, double line, double zoneLow, double zoneHigh,
                                  double oteLow, double oteHigh, double stop, int quantity,
                                  int[] weights, double tickSize, double tickValue, double riskBudget) {
        if (quantity < 1 || !(tickSize > 0) || !(tickValue > 0) || !(riskBudget > 0)) return List.of();
        // A NaN line rounds to price 0 and an infinite budget fits anything: no numbers, no orders.
        if (!Double.isFinite(line) || !Double.isFinite(stop) || !Double.isFinite(tickSize)
                || !Double.isFinite(tickValue) || !Double.isFinite(riskBudget)) return List.of();
        boolean isLong = side == OrderSide.BUY;
        double lo = max(zoneLow, oteLow, line);
        double hi = min(zoneHigh, oteHigh, line);
        double mid = round(line, tickSize);
        double[] px = isLong
                ? new double[] {round(hi, tickSize), mid, round(lo, tickSize)}
                : new double[] {round(lo, tickSize), mid, round(hi, tickSize)};
        for (double p : px) {
            if (isLong ? p <= stop : p >= stop) return List.of();
        }
        int[] qty = split(quantity, weights);
        while (true) {
            double risk = 0;
            int total = 0;
            for (int i = 0; i < 3; i++) {
                risk += qty[i] * Math.abs(px[i] - stop) / tickSize * tickValue;
                total += qty[i];
            }
            if (total == 0) return List.of();
            if (risk <= riskBudget + 1e-6) break;
            // Removing whole contracts and re-splitting keeps the requested shape.
            qty = total == 1 ? cheaper(qty, px, stop, tickSize, tickValue, riskBudget) : split(total - 1, weights);
        }
        List<Rung> out = new ArrayList<>(3);
        for (int i = 0; i < 3; i++) {
            if (qty[i] == 0) continue;
            int last = out.size() - 1;
            if (last >= 0 && Math.abs(out.get(last).price() - px[i]) < tickSize / 2) {
                out.set(last, new Rung(px[i], out.get(last).quantity() + qty[i]));
            } else {
                out.add(new Rung(px[i], qty[i]));
            }
        }
        return List.copyOf(out);
    }

    /** One contract left and rung 0 is too expensive: use the first rung that fits, else none. */
    private static int[] cheaper(int[] qty, double[] px, double stop, double tick, double tickValue, double budget) {
        for (int i = 0; i < 3; i++) {
            if (qty[i] == 0 && Math.abs(px[i] - stop) / tick * tickValue <= budget + 1e-6) {
                int[] q = new int[3];
                q[i] = 1;
                return q;
            }
        }
        return new int[3];
    }

    /**
     * Every weighted rung gets one contract when there are enough, then each further contract goes to
     * the rung furthest below its proportional share; ties go to the rung that fills first.
     * {3,2,1}: 6 -> 3/2/1, 5 -> 2/2/1, 4 -> 2/1/1, 3 -> 1/1/1, 2 -> 1/1/0, 1 -> 1/0/0.
     */
    static int[] split(int quantity, int[] weights) {
        if (weights.length != 3) throw new IllegalArgumentException("three weights required");
        int sum = 0;
        int rungs = 0;
        for (int w : weights) {
            if (w < 0) throw new IllegalArgumentException("negative weight");
            sum += w;
            if (w > 0) rungs++;
        }
        if (sum == 0) throw new IllegalArgumentException("weights sum to 0");
        int[] q = new int[3];
        int used = 0;
        if (quantity >= rungs) {
            for (int i = 0; i < 3; i++) if (weights[i] > 0) { q[i] = 1; used++; }
        }
        for (; used < quantity; used++) {
            int best = -1;
            double bestGap = 0;
            for (int i = 0; i < 3; i++) {
                if (weights[i] == 0) continue;
                double gap = quantity * (double) weights[i] / sum - q[i];
                if (best < 0 || gap > bestGap + 1e-9) { best = i; bestGap = gap; }
            }
            q[best]++;
        }
        return q;
    }

    private static double round(double p, double tick) { return Math.round(p / tick) * tick; }

    /** Tightest lower bound, ignoring NaN, never above the line. */
    private static double max(double a, double b, double line) {
        double m = Double.NEGATIVE_INFINITY;
        if (!Double.isNaN(a)) m = Math.max(m, a);
        if (!Double.isNaN(b)) m = Math.max(m, b);
        return m == Double.NEGATIVE_INFINITY ? line : Math.min(m, line);
    }

    private static double min(double a, double b, double line) {
        double m = Double.POSITIVE_INFINITY;
        if (!Double.isNaN(a)) m = Math.min(m, a);
        if (!Double.isNaN(b)) m = Math.min(m, b);
        return m == Double.POSITIVE_INFINITY ? line : Math.max(m, line);
    }
}
