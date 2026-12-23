package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.config.LucidProfiles;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.entry.EntryLadder;
import com.topstep.trading.lifecycle.LucidAccountProfile;
import com.topstep.trading.risk.RiskConfig;
import com.topstep.trading.strategy.stdvote.StdvOteSizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Trades one variant over the shared setups under the prop-firm account rules, one position at a time. */
final class AccountSim {

    /** How the entry is worked. Same setups, same size cap, same budget for all. */
    enum Entry {
        SINGLE(null), LADDER_3_2_1(new int[] {3, 2, 1}), LADDER_2_2_2(new int[] {2, 2, 2}),
        LADDER_1_2_3(new int[] {1, 2, 3}), MARKET_5M_CLOSE(null);

        final int[] weights;

        Entry(int[] weights) { this.weights = weights; }
    }

    /** {@code advisors} = "" for the plain strategy, else a {@link SignalReplay.Scenario} label. */
    record Variant(Entry entry, FillModel.Exit exit, String advisors) {
        String name() { return entry + "/" + exit + (advisors.isEmpty() ? "" : "/" + advisors); }
    }

    /** The end-of-day trailing loss floor stops rising at {@code lockedFloor}. */
    record Account(String name, double start, double maxLoss, double lockedFloor, double dailyStop) {
        static Account of(String name) {
            if (name.equals("TOPSTEP_50K")) {
                RiskLimits l = RiskLimits.topstep50k();
                return new Account(name, 50_000, l.getMaxLossLimit(), 50_000, l.getMaxDailyLoss());
            }
            if (name.equals("LUCID_FLEX_50K_EVAL")) {
                LucidAccountProfile p = LucidProfiles.flex50kEval();
                return new Account(name, p.startingBalance(), p.maxLossLimit(), p.lockedMllBalance(), p.softDailyLoss());
            }
            throw new IllegalArgumentException("--account wants TOPSTEP_50K or LUCID_FLEX_50K_EVAL, got " + name);
        }
    }

    record Rules(Account account, double riskPerTrade, int maxContracts, int maxTradesPerDay, double commissionPerSide) {}

    record Trade(Setup setup, FillModel.Outcome fill, double net, double risk) {
        double r() { return net / risk; }
    }

    static final class Result {
        final Variant variant;
        final List<Trade> trades = new ArrayList<>();
        /** Why setups were not traded: reason -> count. */
        final Map<String, Integer> notTraded = new TreeMap<>();
        int accountsLost;

        Result(Variant v) { variant = v; }

        double[] r() { return trades.stream().mapToDouble(Trade::r).toArray(); }

        double net() { return trades.stream().mapToDouble(Trade::net).sum(); }

        /** Largest fall of closed-trade P&L from its high, in $ (positive). */
        double maxDrawdown() {
            double sum = 0, peak = 0, worst = 0;
            for (Trade t : trades) {
                sum += t.net();
                peak = Math.max(peak, sum);
                worst = Math.max(worst, peak - sum);
            }
            return worst;
        }
    }

    private static final String TOO_WIDE = "stop too wide for budget";

    private final BarSeries b;
    private final FillModel fills;
    private final Rules rules;
    private final double tickValue;

    AccountSim(BarSeries b, FillModel fills, Rules rules) {
        this.b = b;
        this.fills = fills;
        this.rules = rules;
        this.tickValue = ContractSpecs.tickValue(b.root);
    }

    Result run(Variant v, List<Setup> setups) {
        Result out = new Result(v);
        Account a = rules.account();
        double balance = a.start();
        double high = a.start(); // highest end-of-day balance
        double dayPnl = 0;
        int dayTrades = 0;
        boolean lostToday = false;
        int day = Integer.MIN_VALUE;
        int busyUntil = -1;
        for (int k = 0; k < setups.size(); k++) {
            Setup s = setups.get(k);
            if (b.day[s.bar] != day) {
                day = b.day[s.bar];
                high = Math.max(high, balance);
                dayPnl = 0;
                dayTrades = 0;
                lostToday = false;
            }
            double floor = Math.min(high - a.maxLoss(), a.lockedFloor());
            AdvisorChain.Result adv = v.advisors().isEmpty() ? AdvisorChain.Result.UNCHANGED : s.advice.get(v.advisors());
            String skip = s.bar < busyUntil ? "position open"
                    : lostToday ? "account lost today"
                    : dayPnl <= -a.dailyStop() ? "daily loss stop"
                    : dayTrades >= rules.maxTradesPerDay() ? "trades per day cap"
                    : adv.skip() ? "advisor skip" : null;
            if (skip != null) {
                out.notTraded.merge(skip, 1, Integer::sum);
                continue;
            }
            double budget = StdvOteSizer.riskBudget(rules.riskPerTrade(), a.dailyStop() + dayPnl, balance - floor);
            int replacedAt = k + 1 < setups.size() ? setups.get(k + 1).bar : Integer.MAX_VALUE;
            FillModel.Outcome o = execute(s, v.entry(), v.exit(), adv, budget, replacedAt);
            if (o.qty == 0) {
                out.notTraded.merge(o.reason, 1, Integer::sum);
                if (o.reason.equals(TOO_WIDE) && balance - floor < rules.riskPerTrade()) {
                    // Too little loss room left for even one contract: the account is spent, start a new one.
                    out.accountsLost++;
                    lostToday = true;
                    balance = a.start();
                    high = a.start();
                }
                continue;
            }
            Trade t = trade(s, o);
            out.trades.add(t);
            busyUntil = o.exitBar;
            dayTrades++;
            dayPnl += t.net();
            balance += t.net();
            if (balance <= floor + 1e-9) { // a new account starts, so later data still counts
                out.accountsLost++;
                lostToday = true;
                balance = a.start();
                high = a.start();
            }
        }
        return out;
    }

    Trade trade(Setup s, FillModel.Outcome o) {
        double perPoint = tickValue / b.tick;
        return new Trade(s, o, o.points * perPoint - 2 * rules.commissionPerSide() * o.qty, o.riskPoints * perPoint);
    }

    /** Sizes and works one setup; {@code qty == 0} with a reason when nothing traded. */
    FillModel.Outcome execute(Setup s, Entry entry, FillModel.Exit exit, AdvisorChain.Result adv, double budget, int replacedAt) {
        SetupSnapshot x = s.snap;
        double target = adv.targetOr(x.finalTarget());
        double t1 = s.isLong() ? Math.min(x.target1(), target) : Math.max(x.target1(), target);
        if (entry == Entry.MARKET_5M_CLOSE) {
            int bar = fills.marketBar(s);
            if (bar < 0) return none(s, "NO_SESSION");
            double px = fills.marketPrice(s, bar);
            int dir = s.isLong() ? 1 : -1;
            if (dir * (px - x.stop()) <= 0 || dir * (t1 - px) <= 0) return none(s, "price already past stop or T1");
            int q = adv.quantity(size(px, x.stop(), budget));
            return q == 0 ? none(s, TOO_WIDE) : fills.market(s, bar, px, q, exit, t1, target);
        }
        double line = Math.round(x.entry() / b.tick) * b.tick;
        int q = adv.quantity(size(line, x.stop(), budget));
        List<EntryLadder.Rung> rungs = q == 0 ? List.of()
                : entry.weights == null ? List.of(new EntryLadder.Rung(line, q))
                : EntryLadder.plan(x.side(), x.entry(), x.zoneLow(), x.zoneHigh(), x.oteLow(), x.oteHigh(), x.stop(), q,
                        entry.weights, b.tick, tickValue, budget);
        return rungs.isEmpty() ? none(s, TOO_WIDE) : fills.limits(s, rungs, exit, t1, target, replacedAt);
    }

    private int size(double entry, double stop, double budget) {
        return StdvOteSizer.riskDerived(budget, entry, stop, b.tick, tickValue, RiskConfig.minMicros(), rules.maxContracts()).contracts();
    }

    private static FillModel.Outcome none(Setup s, String reason) {
        FillModel.Outcome o = new FillModel.Outcome();
        o.exitBar = s.bar;
        o.reason = reason;
        return o;
    }
}
