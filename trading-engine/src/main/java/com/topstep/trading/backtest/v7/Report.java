package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.strategy.session.SessionClassifier;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/** report.md, trades.csv and setups.csv. Contains no wall-clock time or path, so two runs are byte-identical. */
final class Report {

    /** Fixed before any multi-year data was seen: the ladder the owner plans to trade, with the live bracket. */
    static final AccountSim.Variant HEADLINE =
            new AccountSim.Variant(AccountSim.Entry.LADDER_3_2_1, FillModel.Exit.LIVE, "");
    static final double IN_SAMPLE = 0.70;
    private static final int FOLDS = 5;

    private final V7Backtest.Options opt;
    private final BarSeries b;
    private final BarSeries smt;
    private final SignalReplay.Result replay;
    private final Map<AccountSim.Variant, AccountSim.Result> results;
    private final AccountSim sim;
    private final AccountSim.Rules rules;
    private final int[] days;
    private final int splitDay;

    Report(V7Backtest.Options opt, BarSeries b, BarSeries smt, SignalReplay.Result replay,
           Map<AccountSim.Variant, AccountSim.Result> results, AccountSim sim, AccountSim.Rules rules) {
        this.opt = opt;
        this.b = b;
        this.smt = smt;
        this.replay = replay;
        this.results = results;
        this.sim = sim;
        this.rules = rules;
        this.days = java.util.Arrays.stream(b.day).distinct().toArray();
        this.splitDay = days[Math.min(days.length - 1, (int) Math.ceil(days.length * IN_SAMPLE))];
    }

    void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("report.md"), markdown(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("trades.csv"), trades(), StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("setups.csv"), setups(), StandardCharsets.UTF_8);
    }

    // ── report.md ───────────────────────────────────────────────────────

    String markdown() {
        AccountSim.Result head = results.get(HEADLINE);
        StringBuilder m = new StringBuilder("# V7 backtest: " + b.root + "\n\n");
        if (days.length < Stats.MIN_DAYS) {
            m.append("> **").append(days.length).append(" trading days. This checks that the machinery works. It is not evidence of an edge.**\n\n");
        }
        m.append("**Verdict for ").append(HEADLINE.name()).append(" (fixed in advance): ").append(verdict(head)).append("**\n\n");
        m.append("Setups approved: ").append(replay.setups().size()).append(", refused by the risk engine: ")
                .append(replay.denied()).append(". Every row below trades the same setups. R = net result / $ at risk on the filled contracts.\n\n");
        m.append("## Variants\n\n| variant | trades | win % | avg R | 95% CI of avg R | t | net $ | profit factor | max DD $ | accounts lost | out-of-sample avg R (n) | deflated Sharpe |\n")
                .append("|---|--:|--:|--:|---|--:|--:|--:|--:|--:|--:|--:|\n");
        for (AccountSim.Result r : results.values()) {
            Stats.Summary s = Stats.summary(r.trades);
            Stats.Summary oos = Stats.summary(part(r, false));
            m.append("| ").append(r.variant.name()).append(" | ").append(s.n()).append(" | ").append(num(100 * s.winRate(), 1))
                    .append(" | ").append(num(s.meanR(), 3)).append(" | ").append(ci(s)).append(" | ").append(num(s.t(), 2))
                    .append(" | ").append(num(s.net(), 2)).append(" | ").append(num(s.profitFactor(), 2)).append(" | ")
                    .append(num(r.maxDrawdown(), 2)).append(" | ").append(r.accountsLost).append(" | ")
                    .append(num(oos.meanR(), 3)).append(" (").append(oos.n()).append(") | ").append(num(dsr(r), 3)).append(" |\n");
        }
        m.append("\nVerdicts:\n\n");
        for (AccountSim.Result r : results.values()) m.append("- ").append(r.variant.name()).append(": ").append(verdict(r)).append('\n');
        m.append("\nWhy setups were not traded:\n\n");
        for (AccountSim.Result r : results.values()) m.append("- ").append(r.variant.name()).append(": ")
                .append(r.notTraded.isEmpty() ? "all traded" : r.notTraded).append('\n');

        m.append("\n## In-sample / out-of-sample (").append(HEADLINE.name()).append(")\n\nSplit by date at trading day ")
                .append(LocalDate.ofEpochDay(splitDay)).append(" (first ").append((int) (IN_SAMPLE * 100))
                .append("% of days in-sample). Nothing was fitted to either part.\n\n").append(HEAD);
        row(m, "in-sample", part(head, true));
        row(m, "out-of-sample", part(head, false));
        walkForward(m, head);

        by(m, "Session", head, t -> t.setup().tags.get("session"));
        by(m, "Side", head, t -> t.setup().snap.side().name());
        by(m, "Weekday (trading day)", head, t -> dayOf(t.setup()).getDayOfWeek().getValue() + " "
                + DayOfWeek.of(dayOf(t.setup()).getDayOfWeek().getValue()));
        by(m, "Month", head, t -> YearMonth.from(dayOf(t.setup())).toString());
        by(m, "Entry model", head, t -> t.setup().tags.get("entry_model"));
        by(m, "PD array", head, t -> t.setup().tags.get("pd_array"));
        by(m, "Exit", head, t -> t.fill().reason);
        advisors(m);

        m.append("\n## Rules used\n\n");
        m.append("- account ").append(rules.account().name()).append(": loss limit $").append(num(rules.account().maxLoss(), 0))
                .append(" trailing the end-of-day high, daily loss stop $").append(num(rules.account().dailyStop(), 0)).append('\n');
        m.append("- $").append(num(rules.riskPerTrade(), 0)).append(" risk per trade, at most ").append(rules.maxContracts())
                .append(" contracts, ").append(rules.maxTradesPerDay()).append(" trades per day, one position at a time\n");
        m.append("- limits fill when price trades through by ").append(opt.fill().throughTicks()).append(" tick(s); stops, flattens and market orders slip ")
                .append(opt.fill().slippageTicks()).append(" tick(s); $").append(num(rules.commissionPerSide(), 2))
                .append(" commission per side per contract; orders live ").append(opt.fill().ttlMinutes()).append(" min\n");
        m.append("- flat and no orders 14:45-17:00 CT, over session holes above 30 min, at rolls\n");
        m.append("- variants counted for the deflated Sharpe: ").append(trials()).append(" (").append(opt.priorTrials()).append(" from earlier runs)\n");
        m.append("- strategy warm-up after a roll: ").append(opt.warmupDays()).append(" days of shifted bars; bars fed: ").append(replay.barsFed()).append('\n');
        m.append("\nEngine settings that differ from the built-in defaults:\n\n");
        boolean any = false;
        for (EngineConfig.Entry e : EngineConfig.current().effectiveEntries()) {
            EngineConfig.Key k = EngineConfig.registered(e.key());
            if (e.source() == EngineConfig.Source.DEFAULT || (k != null && k.secret())) continue;
            m.append("- ").append(e.key()).append(" = ").append(e.value()).append(" (").append(e.source()).append(")\n");
            any = true;
        }
        if (!any) m.append("- none\n");
        for (BarSeries s : List.of(b, smt)) {
            m.append("\n## Data: ").append(s.root).append(s == b ? "" : " (SMT feed)").append("\n\n");
            s.quality.forEach((k, v) -> m.append("- ").append(k).append(": ").append(v).append('\n'));
        }
        return m.toString();
    }

    private static final String HEAD = "| | trades | win % | avg R | 95% CI | net $ |\n|---|--:|--:|--:|---|--:|\n";

    private static void row(StringBuilder m, String name, List<AccountSim.Trade> t) {
        Stats.Summary s = Stats.summary(t);
        m.append("| ").append(name).append(" | ").append(s.n()).append(" | ").append(num(100 * s.winRate(), 1)).append(" | ")
                .append(num(s.meanR(), 3)).append(" | ").append(ci(s)).append(" | ").append(num(s.net(), 2)).append(" |\n");
    }

    private void by(StringBuilder m, String title, AccountSim.Result r, Function<AccountSim.Trade, String> key) {
        Map<String, List<AccountSim.Trade>> g = new TreeMap<>();
        for (AccountSim.Trade t : r.trades) g.computeIfAbsent(key.apply(t), k -> new ArrayList<>()).add(t);
        m.append("\n## ").append(title).append(" (").append(r.variant.name()).append(")\n\n").append(HEAD);
        g.forEach((k, v) -> row(m, k, v));
    }

    /** Folds by date; from the second on, also the result of trading whichever variant was best so far. */
    private void walkForward(StringBuilder m, AccountSim.Result head) {
        m.append("\n### Walk-forward\n\n").append(FOLDS).append(" equal date blocks. \"Best so far\" picks the plain variant with the highest avg R")
                .append(" on all earlier blocks and trades it on the next one.\n\n").append(HEAD);
        List<AccountSim.Trade> picked = new ArrayList<>();
        for (int f = 0; f < FOLDS; f++) {
            int lo = days[f * days.length / FOLDS];
            int hi = f == FOLDS - 1 ? Integer.MAX_VALUE : days[(f + 1) * days.length / FOLDS];
            row(m, "block " + (f + 1) + " from " + LocalDate.ofEpochDay(lo), between(head, lo, hi));
            AccountSim.Result best = results.values().stream()
                    .filter(r -> r.variant.advisors().isEmpty() && !between(r, Integer.MIN_VALUE, lo).isEmpty())
                    .max(Comparator.comparingDouble(r -> Stats.summary(between(r, Integer.MIN_VALUE, lo)).meanR())).orElse(null);
            if (best != null) picked.addAll(between(best, lo, hi));
        }
        row(m, "best so far, blocks 2-" + FOLDS, picked);
    }

    private void advisors(StringBuilder m) {
        if (opt.scenarios().isEmpty()) return;
        m.append("\n## Advisors\n\nEach scenario ran on the same setups as the plain strategy. SHADOW never changes a trade.")
                .append(" An advisor without data for a setup (missing, stale, still warming up) passes it unchanged.\n\n")
                .append("| scenario | setups an advisor had data for | skipped | sized down | target pulled in |\n|---|--:|--:|--:|--:|\n");
        for (SignalReplay.Scenario s : opt.scenarios()) {
            int answered = 0, skipped = 0, smaller = 0, closer = 0;
            for (Setup x : replay.setups()) {
                AdvisorChain.Result r = x.advice.get(s.label());
                if (r.advices().stream().anyMatch(a -> !a.features().isEmpty() || a.skip() || a.sizeMultiplier() < 1
                        || !Double.isNaN(a.targetOverride()))) answered++;
                if (r.skip()) skipped++;
                if (r.sizeMultiplier() < 1) smaller++;
                if (!Double.isNaN(r.target())) closer++;
            }
            m.append("| ").append(s.label()).append(" | ").append(answered).append(" | ").append(skipped).append(" | ")
                    .append(smaller).append(" | ").append(closer).append(" |\n");
            if (answered == 0 && !replay.setups().isEmpty()) {
                m.append("\n**No advisor had data for ").append(s.label()).append(" (not in this build, or no historical data for these dates):")
                        .append(" its rows equal the plain strategy and say nothing about the advisor.**\n\n");
            }
        }
    }

    private String verdict(AccountSim.Result r) {
        return Stats.verdict(Stats.summary(r.trades), Stats.summary(part(r, false)), dsr(r), days.length);
    }

    private int trials() { return results.size() + opt.priorTrials(); }

    private double dsr(AccountSim.Result r) {
        double[] sharpes = results.values().stream().map(AccountSim.Result::r).filter(x -> !Double.isNaN(Stats.sd(x)))
                .mapToDouble(x -> Stats.mean(x) / Stats.sd(x)).toArray();
        return Stats.deflatedSharpe(r.r(), sharpes, trials());
    }

    private List<AccountSim.Trade> part(AccountSim.Result r, boolean inSample) {
        return inSample ? between(r, Integer.MIN_VALUE, splitDay) : between(r, splitDay, Integer.MAX_VALUE);
    }

    private List<AccountSim.Trade> between(AccountSim.Result r, int fromDay, int toDay) {
        return r.trades.stream().filter(t -> b.day[t.setup().bar] >= fromDay && b.day[t.setup().bar] < toDay).toList();
    }

    private LocalDate dayOf(Setup s) { return LocalDate.ofEpochDay(b.day[s.bar]); }

    // ── CSV ─────────────────────────────────────────────────────────────

    String trades() {
        StringBuilder c = new StringBuilder("variant,decision_utc,side,contract,session,entry_model,pd_array,signal_entry,stop,target1,final_target,"
                + "contracts,avg_entry,entry_bar_utc,avg_exit,exit_bar_utc,exit_reason,risk_usd,net_usd,r,rung_contracts,sample\n");
        for (AccountSim.Result r : results.values()) {
            for (AccountSim.Trade t : r.trades) {
                Setup s = t.setup();
                FillModel.Outcome o = t.fill();
                line(c, r.variant.name(), known(s), s.snap.side(), s.tags.get("contract"), s.tags.get("session"), s.tags.get("entry_model"),
                        s.tags.get("pd_array"), num(s.snap.entry(), 2), num(s.snap.stop(), 2), num(s.snap.target1(), 2), num(s.snap.finalTarget(), 2),
                        o.qty, num(o.avgEntry, 4), b.time(o.entryBar), num(o.avgExit, 4), b.time(o.exitBar), o.reason,
                        num(t.risk(), 2), num(t.net(), 2), num(t.r(), 4), rungs(o), b.day[s.bar] < splitDay ? "in" : "out");
            }
        }
        return c.toString();
    }

    /** One row per approved setup. Everything after {@code y_filled} comes from later bars: labels, never inputs. */
    String setups() {
        TreeSet<String> names = new TreeSet<>();
        List<Map<String, Double>> feats = new ArrayList<>();
        for (Setup s : replay.setups()) {
            Map<String, Double> f = new TreeMap<>(s.snap.features());
            for (AdvisorChain.Result a : s.advice.values()) f.putAll(a.features());
            feats.add(f);
            names.addAll(f.keySet());
        }
        List<Object> head = new ArrayList<>(List.of("bar_open_utc", "decision_utc", "symbol", "contract", "side", "decision_close", "entry", "stop", "target1", "target2",
                "final_target", "zone_low", "zone_high", "ote_low", "ote_high", "quantity", "session", "minute_et", "weekday", "entry_model", "pd_array"));
        head.addAll(names);
        int k = 0;
        for (SignalReplay.Scenario s : opt.scenarios()) {
            k++;
            head.addAll(List.of("adv" + k + "_skip", "adv" + k + "_multiplier", "adv" + k + "_target"));
        }
        head.addAll(List.of("y_filled", "y_fill_bar_utc", "y_t1_before_stop", "y_t1_exit", "y_r_t1", "y_r_live", "y_mfe_r", "y_mae_r",
                "y_ladder321_filled", "y_ladder321_r_live", "y_taken_headline", "y_label_end_utc"));
        StringBuilder c = new StringBuilder();
        line(c, head.toArray());
        Collection<Setup> taken = results.get(HEADLINE).trades.stream().map(AccountSim.Trade::setup).toList();
        for (int i = 0; i < feats.size(); i++) {
            Setup s = replay.setups().get(i);
            List<Object> v = new ArrayList<>(List.of(s.snap.decisionTime(), known(s), b.root, s.tags.get("contract"), s.snap.side(), num(b.close[s.bar], 2),
                    num(s.snap.entry(), 2), num(s.snap.stop(), 2), num(s.snap.target1(), 2), num(s.target2, 2), num(s.snap.finalTarget(), 2),
                    num(s.snap.zoneLow(), 2), num(s.snap.zoneHigh(), 2), num(s.snap.oteLow(), 4), num(s.snap.oteHigh(), 4), s.snap.quantity(),
                    s.tags.get("session"), b.time(s.bar).atZone(SessionClassifier.ET).toLocalTime().toSecondOfDay() / 60,
                    dayOf(s).getDayOfWeek().getValue(), s.tags.get("entry_model"), s.tags.get("pd_array")));
            for (String n : names) v.add(num(feats.get(i).getOrDefault(n, Double.NaN), 6));
            for (AdvisorChain.Result a : s.advice.values()) {
                v.add(a.skip() ? 1 : 0);
                v.add(num(a.sizeMultiplier(), 4));
                v.add(num(a.target(), 2));
            }
            labels(v, s, taken.contains(s));
            line(c, v.toArray());
        }
        return c.toString();
    }

    /** Each label works the setup alone at the full budget: no account state, no other trade in the way. */
    private void labels(List<Object> v, Setup s, boolean taken) {
        AdvisorChain.Result plain = AdvisorChain.Result.UNCHANGED;
        double budget = rules.riskPerTrade();
        int never = Integer.MAX_VALUE;
        FillModel.Outcome t1 = sim.execute(s, AccountSim.Entry.SINGLE, FillModel.Exit.T1, plain, budget, never);
        FillModel.Outcome live = sim.execute(s, AccountSim.Entry.SINGLE, FillModel.Exit.LIVE, plain, budget, never);
        FillModel.Outcome hold = sim.execute(s, AccountSim.Entry.SINGLE, FillModel.Exit.HOLD, plain, budget, never);
        FillModel.Outcome ladder = sim.execute(s, AccountSim.Entry.LADDER_3_2_1, FillModel.Exit.LIVE, plain, budget, never);
        boolean f = t1.qty > 0;
        double r = Math.abs(s.snap.entry() - s.snap.stop());
        v.add(f ? 1 : 0);
        v.add(f ? b.time(t1.entryBar) : "");
        v.add(!f ? "" : t1.targetHit ? 1 : 0);
        v.add(t1.reason);
        v.add(f ? num(sim.trade(s, t1).r(), 4) : "");
        v.add(f ? num(sim.trade(s, live).r(), 4) : "");
        v.add(f ? num(hold.mfe / r, 4) : "");
        v.add(f ? num(hold.mae / r, 4) : "");
        v.add(rungs(ladder));
        v.add(ladder.qty > 0 ? num(sim.trade(s, ladder).r(), 4) : "");
        v.add(taken ? 1 : 0);
        int end = Math.max(Math.max(t1.exitBar, live.exitBar), Math.max(hold.exitBar, ladder.exitBar));
        v.add(Instant.ofEpochSecond(b.ts[end] + 60));
    }

    /** The moment the decision was known: the close of the deciding bar. */
    private Instant known(Setup s) { return Instant.ofEpochSecond(b.ts[s.bar] + 60); }

    /** Contracts filled per rung, first-reached rung first, e.g. 3|2|0. */
    private static String rungs(FillModel.Outcome o) {
        StringBuilder s = new StringBuilder();
        for (int q : o.rungQty) s.append(s.isEmpty() ? "" : "|").append(q);
        return s.toString();
    }

    private static void line(StringBuilder c, Object... cells) {
        for (int i = 0; i < cells.length; i++) c.append(i == 0 ? "" : ",").append(cells[i]);
        c.append('\n');
    }

    private static String ci(Stats.Summary s) {
        return Double.isNaN(s.ciLow()) ? "n/a" : num(s.ciLow(), 3) + " to " + num(s.ciHigh(), 3);
    }

    /** NaN = empty cell. */
    static String num(double d, int decimals) {
        if (!Double.isFinite(d)) return "";
        String s = String.format(Locale.ROOT, "%." + decimals + "f", d);
        return s.matches("-0(\\.0*)?") ? s.substring(1) : s;
    }
}
