package com.topstep.trading.backtest.v7;

import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.strategy.TradeTier;

import java.util.ArrayList;
import java.util.List;

/**
 * Life of ONE order group on 1m bars, from the bar after the decision until flat. A 1m bar does not say
 * in which order its prices traded, so every doubt is settled against the trade:
 * <ul>
 *   <li>a resting limit (entry or target) fills only when price trades THROUGH it by {@code throughTicks},
 *       at the limit, never better. Only an entry that arrives with price already past it executes at the
 *       next bar's open plus slippage, as a real marketable limit does;</li>
 *   <li>stop and target in the same bar = stop; stop in the entry bar = stop; a target in a bar that
 *       filled an entry does not count; a first target and the breakeven stop it creates in the same bar =
 *       the rest goes out at that stop;</li>
 *   <li>a stop fills at the stop or the bar's open, whichever is worse, plus slippage;</li>
 *   <li>flat at 14:45 CT and before every session hole, roll or end of data, plus slippage.</li>
 * </ul>
 */
final class FillModel {

    /** LIVE = the broker bracket the engine places (tier partials, then breakeven stop). T1 = all out at T1. HOLD = stop only (labels). */
    enum Exit { LIVE, T1, HOLD }

    record Params(int throughTicks, int slippageTicks, int ttlMinutes) {}

    /** BracketOrderManager.BREAKEVEN_BUFFER_TICKS. */
    private static final int BREAKEVEN_BUFFER_TICKS = 2;

    /** What happened. {@code qty == 0}: never filled and {@code exitBar} is where the order died. */
    static final class Outcome {
        int qty;
        double avgEntry = Double.NaN;
        int entryBar = -1;
        int exitBar;
        double avgExit = Double.NaN;
        /** Sum over contracts of exit minus entry in the trade's direction, in points. */
        double points;
        /** Planned risk in points: sum over filled contracts of |order price - initial stop|. */
        double riskPoints;
        double mfe;
        double mae;
        String reason = "";
        int[] rungQty = new int[0];
        boolean targetHit;
    }

    private record Level(double price, int qty) {}

    private final BarSeries b;
    private final Params p;

    FillModel(BarSeries b, Params p) {
        this.b = b;
        this.p = p;
    }

    /**
     * Resting limits.
     *
     * @param replacedAt bar on whose close a newer setup replaces this order if nothing has filled yet
     */
    Outcome limits(Setup s, List<EntryLadder.Rung> rungs, Exit exit, double target1, double targetFinal, int replacedAt) {
        return run(s, rungs, exit, target1, targetFinal, Math.min(replacedAt, s.cancelBar), -1, Double.NaN);
    }

    /** Bar whose close is the close of the 5m bar containing the decision; -1 when no market order can be sent there. */
    int marketBar(Setup s) {
        long end = Math.floorDiv(b.ts[s.bar], 300L) * 300L + 300L;
        int i = s.bar;
        while (!b.sessionEnd[i] && b.ts[i + 1] < end) i++;
        return b.sessionEnd[i] || b.blocked[i + 1] ? -1 : i;
    }

    /** Market fill price at {@link #marketBar}: that close plus adverse slippage. */
    double marketPrice(Setup s, int bar) {
        return b.close[bar] + (s.isLong() ? 1 : -1) * p.slippageTicks() * b.tick;
    }

    Outcome market(Setup s, int bar, double price, int qty, Exit exit, double target1, double targetFinal) {
        return run(s, List.of(new EntryLadder.Rung(price, qty)), exit, target1, targetFinal, Integer.MAX_VALUE, bar, price);
    }

    private Outcome run(Setup s, List<EntryLadder.Rung> rungs, Exit exit, double t1, double tFinal,
                        int cancelBar, int marketBar, double marketPrice) {
        // Everything below is written for a long; a short is mirrored by the sign.
        int dir = s.isLong() ? 1 : -1;
        double through = p.throughTicks() * b.tick;
        double slip = p.slippageTicks() * b.tick;
        double stop = dir * s.snap.stop();
        long expires = b.ts[s.bar] + 60 + p.ttlMinutes() * 60L;
        Outcome o = new Outcome();
        o.rungQty = new int[rungs.size()];
        List<Level> levels = new ArrayList<>();
        int open = 0;
        double cost = 0;     // sum of entry prices
        double proceeds = 0; // sum of exit prices
        boolean working = true;
        int start = s.bar + 1;
        if (marketBar >= 0) {
            start = marketBar + 1;
            working = false;
            open = o.qty = o.rungQty[0] = rungs.get(0).quantity();
            cost = dir * marketPrice * open;
            o.entryBar = marketBar;
            o.riskPoints = cost - stop * open;
            levels = levels(s, dir, exit, cost / open, open, t1, tFinal);
        } else if (b.sessionEnd[s.bar]) {
            o.exitBar = s.bar;
            o.reason = "NO_SESSION";
            return o;
        }
        for (int i = start; ; i++) {
            double barOpen = dir * b.open[i];
            double lo = dir > 0 ? b.low[i] : -b.high[i];
            double hi = dir > 0 ? b.high[i] : -b.low[i];
            double close = dir * b.close[i];
            o.exitBar = i;
            if (b.blocked[i]) {
                return finish(o, dir, open, cost, proceeds + open * (barOpen - slip), "FLATTEN_1445CT");
            }
            if (working && (b.ts[i] >= expires || (o.qty == 0 && i > cancelBar))) {
                working = false;
                if (o.qty == 0) {
                    o.exitBar = i - 1;
                    o.reason = b.ts[i] >= expires ? "TTL" : "CANCELLED";
                    return o;
                }
            }
            boolean filledNow = false;
            if (working) {
                for (int r = 0; r < rungs.size(); r++) {
                    double limit = dir * rungs.get(r).price();
                    int q = rungs.get(r).quantity();
                    // The order arrives when price is already past its limit: it executes at the market at once.
                    boolean marketable = i == start && barOpen < limit - 1e-9;
                    if (o.rungQty[r] == 0 && (marketable || lo <= limit - through + 1e-9)) {
                        o.rungQty[r] = q;
                        o.qty += q;
                        open += q;
                        cost += (marketable ? Math.min(limit, barOpen + slip) : limit) * q;
                        o.riskPoints += (limit - stop) * q;
                        filledNow = true;
                        if (o.entryBar < 0) o.entryBar = i;
                    }
                }
                if (filledNow) levels = levels(s, dir, exit, cost / o.qty, o.qty, t1, tFinal);
            }
            if (open > 0) {
                double avg = cost / o.qty;
                if (lo <= stop + 1e-9) {
                    double px = Math.min(stop, barOpen) - slip;
                    o.mae = Math.max(o.mae, avg - px);
                    return finish(o, dir, open, cost, proceeds + open * px, o.targetHit ? "BREAKEVEN_STOP" : "STOP");
                }
                o.mae = Math.max(o.mae, avg - lo);
                if (!filledNow) {
                    o.mfe = Math.max(o.mfe, hi - avg);
                    boolean first = !o.targetHit;
                    while (!levels.isEmpty() && hi >= levels.get(0).price() + through - 1e-9) {
                        Level l = levels.remove(0);
                        open -= l.qty();
                        proceeds += l.price() * l.qty();
                        o.targetHit = true;
                        working = false; // a target filled: remaining rungs are cancelled
                    }
                    if (open == 0) return finish(o, dir, 0, cost, proceeds, "TARGET");
                    if (o.targetHit && first) {
                        stop = Math.max(stop, avg + BREAKEVEN_BUFFER_TICKS * b.tick);
                        // The bar also traded at the new stop. Whether that was before or after the target is
                        // unknown, and from here on nothing ends worse than this stop: count it as hit.
                        if (lo <= stop + 1e-9) {
                            return finish(o, dir, open, cost, proceeds + open * (Math.min(stop, close) - slip), "BREAKEVEN_STOP");
                        }
                    }
                }
            }
            if (b.sessionEnd[i]) {
                String why = i == b.n - 1 ? "END_OF_DATA" : b.seg[i + 1] != b.seg[i] ? "ROLL" : "SESSION_END";
                return finish(o, dir, open, cost, proceeds + open * (close - slip), why);
            }
        }
    }

    private Outcome finish(Outcome o, int dir, int open, double cost, double proceeds, String reason) {
        o.reason = reason;
        if (o.qty > 0) {
            o.avgEntry = dir * cost / o.qty;
            o.avgExit = dir * proceeds / o.qty;
            o.points = proceeds - cost;
        }
        return o;
    }

    /**
     * Take-profit levels in the mirrored (long) frame, nearest first. LIVE copies LiveEngineRunner /
     * BracketOrderManager: one contract rides to the signal target; two take 1 at the first and 1 at the
     * last tier multiple; more follow the tier's percentages. Multiples count from the average fill.
     * {@code tFinal} caps every level only when an advisor pulled the target closer.
     */
    private List<Level> levels(Setup s, int dir, Exit exit, double avg, int qty, double t1, double tFinal) {
        List<Level> out = new ArrayList<>();
        if (exit == Exit.HOLD) return out;
        if (exit == Exit.T1) {
            out.add(new Level(dir * t1, qty));
            return out;
        }
        double fin = dir * tFinal;
        double cap = tFinal == s.snap.finalTarget() ? Double.POSITIVE_INFINITY : fin;
        TradeTier tier = s.tier;
        double risk = avg - dir * s.snap.stop();
        double[][] parts = tier.getPartialProfitTargets();
        if (qty == 1) {
            out.add(new Level(fin, 1));
        } else if (qty == 2) {
            out.add(new Level(Math.min(cap, tick(avg + risk * parts[0][0])), 1));
            out.add(new Level(Math.min(cap, tick(avg + risk * parts[parts.length - 1][0])), 1));
        } else {
            int left = qty;
            for (int i = 0; i < parts.length && left > 0; i++) {
                int q = i == parts.length - 1 ? left : Math.min(left, Math.max(1, (int) Math.round(qty * parts[i][1])));
                out.add(new Level(Math.min(cap, tick(avg + risk * parts[i][0])), q));
                left -= q;
            }
        }
        return out;
    }

    private double tick(double x) { return Math.round(x / b.tick) * b.tick; }
}
