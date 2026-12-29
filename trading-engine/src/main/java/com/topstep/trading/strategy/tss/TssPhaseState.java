package com.topstep.trading.strategy.tss;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.risk.DayStateFile;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * EVAL / FUNDED accounting for one TSS account: booked phase profit against the $3,000 target, and the share of it
 * that the best day made (Topstep's consistency rule, 55% in the spec; informational here, it ends nothing).
 * EVAL ends at the target; FUNDED never ends (the owner takes payouts, which the engine cannot see).
 */
public final class TssPhaseState implements TssPhaseTracker {

    public enum Phase { EVAL, FUNDED }

    public static final double TARGET = 3000;
    public static final double CONSISTENCY = 0.55;
    private static final double EPS = 1e-6;

    private final Phase phase;
    private double phaseProfit;
    private boolean finished;
    /** Best booked day before {@link #day}, and the day being counted now. */
    private double bestEarlier;
    private LocalDate bestEarlierDay;
    private LocalDate day;
    private double dayPnl;

    public TssPhaseState(Phase phase) { this.phase = phase; }

    /** {@code account.phase}, the key COMBINED uses too; any other value stops the start. */
    public static TssPhaseState fromConfig() {
        String raw = EngineConfig.current().getString("account.phase", "EVAL").trim();
        Phase p = Arrays.stream(Phase.values()).filter(v -> v.name().equalsIgnoreCase(raw)).findFirst()
                .orElseThrow(() -> new IllegalStateException("account.phase='" + raw + "' is not one of " + Arrays.toString(Phase.values())));
        return new TssPhaseState(p);
    }

    public Phase phase() { return phase; }

    @Override public synchronized void booked(double pnl, LocalDate on) {
        if (!on.equals(day)) {
            closeDay();
            day = on;
            dayPnl = 0;
        }
        dayPnl += pnl;
        phaseProfit += pnl;
        if (phase == Phase.EVAL && !finished && phaseProfit >= TARGET - EPS) finished = true;
    }

    private void closeDay() {
        if (day != null && dayPnl > bestEarlier) {
            bestEarlier = dayPnl;
            bestEarlierDay = day;
        }
    }

    @Override public synchronized double phaseProfit() { return phaseProfit; }

    /** The best day's share of the phase profit, NaN while nothing was made. */
    public synchronized double bestDayShare() {
        double best = Math.max(bestEarlier, day == null ? 0 : dayPnl);
        return phaseProfit > EPS ? best / phaseProfit : Double.NaN;
    }

    @Override public synchronized String blocked() {
        return finished ? String.format(Locale.ROOT, "EVAL PASSED (+$%,.0f): stop. Activate the funded account, set account.phase=FUNDED, reset state", TARGET) : null;
    }

    @Override public synchronized String status() {
        double share = bestDayShare();
        return String.format(Locale.ROOT, "phase %s, phase profit %s%s, best day %s of it (consistency limit %.0f%%)%s",
                phase, usd(phaseProfit), phase == Phase.EVAL ? String.format(Locale.ROOT, " of $%,.0f", TARGET) : "",
                Double.isNaN(share) ? "-" : String.format(Locale.ROOT, "%.0f%%", share * 100), CONSISTENCY * 100,
                finished ? ", TARGET REACHED: no more trades" : "");
    }

    @Override public synchronized Map<String, String> snapshot() {
        Map<String, String> m = new TreeMap<>();
        m.put("phase", phase.name());
        m.put("phaseProfit", String.valueOf(phaseProfit));
        m.put("finished", String.valueOf(finished));
        m.put("bestEarlier", String.valueOf(bestEarlier));
        m.put("bestEarlierDay", bestEarlierDay == null ? "" : bestEarlierDay.toString());
        m.put("day", day == null ? "" : day.toString());
        m.put("dayPnl", String.valueOf(dayPnl));
        return m;
    }

    /** A saved phase of another kind starts this one at $0, like COMBINED's state file does. */
    @Override public synchronized void restore(Map<String, String> m) {
        if (m.isEmpty()) return;
        Phase saved = Phase.valueOf(String.valueOf(m.get("phase")));
        double profit = DayStateFile.number(m, "phaseProfit"), best = DayStateFile.number(m, "bestEarlier"), today = DayStateFile.number(m, "dayPnl");
        boolean done = DayStateFile.flag(m, "finished");
        LocalDate bestDay = m.getOrDefault("bestEarlierDay", "").isEmpty() ? null : LocalDate.parse(m.get("bestEarlierDay"));
        LocalDate on = m.getOrDefault("day", "").isEmpty() ? null : LocalDate.parse(m.get("day"));
        if (saved != phase) {
            System.out.println("[TSS] NEW PHASE: account.phase changed from " + saved + " to " + phase + ", so the phase profit starts at $0 (it was " + usd(profit) + ")");
            return;
        }
        phaseProfit = profit;
        finished = done;
        bestEarlier = best;
        bestEarlierDay = bestDay;
        day = on;
        dayPnl = today;
    }

    static String usd(double v) { return String.format(Locale.ROOT, "%s$%,.2f", v < 0 ? "-" : "+", Math.abs(v)); }
}
