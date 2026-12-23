package com.topstep.trading.risk;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradingSessionCalendar;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * {@code live.strategy=COMBINED}: how much one trade may risk, when the Topstep trading day ends early, and how far the
 * account is in its phase. Decides and remembers; it sends nothing. The caller closes and cancels when
 * {@link #blocked} gives a reason.
 *
 * <p>All dollars are before fees, because the engine does not book fees. The day rolls at 17:00 Chicago time. Every
 * booking is written to disk at once, so a restart neither re-opens an ended day nor forgets the phase profit.
 */
public final class CombinedLimits {

    public enum Phase { EVAL, FUNDED }

    public static final String STATE_FILE = "combined.state";
    /** The scale of the backtest: MNQ, and $2 a point for one contract. */
    public static final int MAX_CONTRACTS = 5;
    public static final double POINT_VALUE = 2.0;
    public static final double MOMENTUM_STOP_POINTS = 55;

    private static final double EPS = 1e-6;

    /**
     * @param maxDailyWin  $ of the phase's daily win cap; infinite when only the phase target caps a day
     * @param maxDailyLoss positive $
     */
    public record Settings(Phase phase, double maxRisk, double maxDailyWin, double maxDailyLoss, double phaseTarget) {

        /** @param accountDailyLoss the daily loss limit of the account itself; ours may not be looser */
        public static Settings fromConfig(double accountDailyLoss) {
            String raw = EngineConfig.current().getString("account.phase", "EVAL").trim();
            Phase phase = Arrays.stream(Phase.values()).filter(p -> p.name().equalsIgnoreCase(raw)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("account.phase='" + raw + "' is not one of " + Arrays.toString(Phase.values())));
            // All are read, so that a typo in the other phase's key shows up today and not on the day of the switch.
            double risk = dollars("combined.maxRiskPerTrade", 550);
            double win = dollars("combined.eval.maxDailyWin", 1550);
            double evalLoss = loss("combined.eval.maxDailyLoss", 1000, risk, accountDailyLoss);
            double fundedLoss = loss("combined.funded.maxDailyLoss", 700, risk, accountDailyLoss);
            double target = dollars("combined.phaseTarget", 3000);
            boolean eval = phase == Phase.EVAL;
            return new Settings(phase, risk, eval ? win : Double.POSITIVE_INFINITY, eval ? evalLoss : fundedLoss, target);
        }

        /** Unlike other keys an unreadable value is an error: these are the safety limits, and none can be switched off. */
        private static double dollars(String key, double byDefault) {
            String raw = EngineConfig.current().getRaw(key);
            if (raw == null || raw.isBlank()) return byDefault;
            double v;
            try {
                v = Double.parseDouble(raw.trim());
            } catch (NumberFormatException e) {
                v = Double.NaN;
            }
            if (!(v > 0) || Double.isInfinite(v)) {
                throw new IllegalStateException(key + "='" + raw + "' must be an amount above 0 (it cannot be switched off)");
            }
            return v;
        }

        private static double loss(String key, double byDefault, double risk, double accountDailyLoss) {
            double v = dollars(key, byDefault);
            if (v > accountDailyLoss) {
                throw new IllegalStateException(String.format(Locale.ROOT, "%s=%.0f is more than the account's own daily loss limit of $%.0f", key, v, accountDailyLoss));
            }
            if (risk > v) {
                throw new IllegalStateException(String.format(Locale.ROOT, "combined.maxRiskPerTrade=%.0f is more than %s=%.0f", risk, key, v));
            }
            return v;
        }
    }

    private final Settings settings;
    private final DayStateFile file;
    private final Consumer<LocalDate> onNewDay;
    /** {@link Settings#maxDailyLoss}, or less when tightened while running. */
    private double maxDailyLoss;

    // ── what the file holds ──
    /** Topstep trading day {@link #dayPnl} and {@link #ended} belong to; null before the first use. */
    private LocalDate day;
    private double dayPnl;
    /** Why this day is over; empty while it is not. */
    private String ended = "";
    /** Booked since the phase started, today included. */
    private double phaseProfit;
    /** The phase target was reached: no trades until the owner starts a new phase. */
    private boolean finished;
    /** Who opened the latest trade; null when unknown. */
    private LiveStrategy owner;
    /** An order or a trade is open, or its result is not booked yet. */
    private boolean exposed;

    /** @param onNewDay told the new trading day, before anything of it is counted */
    public CombinedLimits(Settings settings, Path stateFile, Consumer<LocalDate> onNewDay) {
        this.settings = settings;
        this.maxDailyLoss = settings.maxDailyLoss();
        this.file = new DayStateFile(stateFile);
        this.onNewDay = onNewDay;
        load();
    }

    private void load() {
        Map<String, String> m = file.load();
        if (m.isEmpty()) {
            log("no saved state in " + file.path() + ": phase " + settings.phase() + " starts at $0");
            return;
        }
        try {
            Phase saved = Phase.valueOf(String.valueOf(m.get("phase")));
            double pnl = DayStateFile.number(m, "dayPnl"), profit = DayStateFile.number(m, "phaseProfit");
            boolean isFinished = DayStateFile.flag(m, "finished"), isExposed = DayStateFile.flag(m, "exposed");
            LocalDate date = LocalDate.parse(m.getOrDefault("day", ""));
            LiveStrategy by = m.getOrDefault("owner", "").isEmpty() ? null : LiveStrategy.valueOf(m.get("owner"));
            // A trade that is still open keeps its owner, whatever happens to the phase.
            owner = by;
            exposed = isExposed;
            if (saved != settings.phase()) {
                log("NEW PHASE: account.phase changed from " + saved + " to " + settings.phase() + ", so the phase profit starts at $0 (it was "
                        + usd(profit) + ")");
                return;
            }
            day = date;
            dayPnl = pnl;
            phaseProfit = profit;
            finished = isFinished;
            ended = m.getOrDefault("ended", "");
        } catch (RuntimeException e) {   // DateTimeParseException is not an IllegalArgumentException
            file.discard(e.getMessage());
        }
    }

    private void save() {
        Map<String, String> m = new TreeMap<>();
        m.put("phase", settings.phase().name());
        m.put("phaseProfit", String.valueOf(phaseProfit));
        m.put("finished", String.valueOf(finished));
        m.put("day", String.valueOf(day));
        m.put("dayPnl", String.valueOf(dayPnl));
        m.put("ended", ended);
        m.put("owner", owner == null ? "" : owner.name());
        m.put("exposed", String.valueOf(exposed));
        file.save(m);
    }

    // ── size ────────────────────────────────────────────────────────────

    /** MNQ contracts for this stop, 0 when not even one fits. */
    public static int contracts(double stopPoints, double maxRisk) {
        if (!(stopPoints > 0) || !(maxRisk > 0)) return 0;
        return (int) Math.min(MAX_CONTRACTS, Math.floor(maxRisk / (POINT_VALUE * stopPoints) + 1e-9));
    }

    public Settings settings() { return settings; }

    /** The dashboard may lower the daily loss limit, never raise it. */
    public synchronized void tightenDailyLoss(double dollars) {
        if (dollars > 0) maxDailyLoss = Math.min(settings.maxDailyLoss(), dollars);
    }

    // ── the day ─────────────────────────────────────────────────────────

    /** $ at which today ends as a win: the phase's cap, or less when the phase target is closer. */
    public synchronized double winLimit(Instant now) {
        roll(now);
        return Math.min(settings.maxDailyWin(), settings.phaseTarget() - (phaseProfit - dayPnl));
    }

    private void roll(Instant now) {
        LocalDate today = TradingSessionCalendar.sessionDate(now);   // 18:00 New York is 17:00 Chicago, all year
        if (today.equals(day)) return;
        if (day != null) log("new trading day " + today + "; " + day + " booked " + usd(dayPnl) + ", phase profit " + usd(phaseProfit));
        day = today;
        dayPnl = 0;
        ended = "";
        onNewDay.accept(today);
        save();
    }

    /** A closed trade, or a part of one. */
    public synchronized void booked(double pnl, Instant now) {
        roll(now);
        dayPnl += pnl;
        phaseProfit += pnl;
        if (!finished && phaseProfit >= settings.phaseTarget() - EPS) {
            finished = true;
            log("!".repeat(60));
            log(finishedText());
            log("!".repeat(60));
        }
        save();
    }

    /**
     * Ends the day when it has reached a limit.
     *
     * @param openBest  $ of the open position at the best price of the last minute, {@code openWorst} at the worst
     * @return why no trade may be open or opened now, null while trading goes on
     */
    public synchronized String check(Instant now, double openBest, double openWorst) {
        roll(now);
        if (ended.isEmpty() && !finished) {
            double win = winLimit(now);
            if (dayPnl + openWorst <= -maxDailyLoss + EPS) {
                end(String.format(Locale.ROOT, "DAILY LOSS STOP: the day was at %s, limit -$%.2f", usd(dayPnl + openWorst), maxDailyLoss));
            } else if (dayPnl + openBest >= win - EPS) {
                end(String.format(Locale.ROOT, "DAILY WIN STOP: the day was at %s, limit +$%.2f%s", usd(dayPnl + openBest), win,
                        win < settings.maxDailyWin() ? " (what was left to the phase target)" : ""));
            }
        }
        return blocked(now);
    }

    private void end(String why) {
        ended = why;
        log(why + ": no more trades until 17:00 Chicago time");
        save();
    }

    /** Why nothing may be open or opened now, null while trading goes on. */
    public synchronized String blocked(Instant now) {
        roll(now);
        return finished ? finishedText() : ended.isEmpty() ? null : ended;
    }

    private String finishedText() {
        String target = String.format(Locale.ROOT, "(+$%,.0f)", settings.phaseTarget());
        return settings.phase() == Phase.EVAL
                ? "EVAL PASSED " + target + ": stop. Activate the funded account, set account.phase=FUNDED, reset state"
                : "HANDOFF: big day done " + target + ". The owner trades the $250 days himself.";
    }

    // ── the open trade ──────────────────────────────────────────────────

    /** An entry of {@code strategy} is about to be sent. */
    public synchronized void opening(LiveStrategy strategy) {
        owner = strategy;
        exposed = true;
        save();
    }

    public synchronized LiveStrategy owner() { return owner; }

    /** @param open an order rests, a trade is open, or a close is not booked yet */
    public synchronized void exposed(boolean open) {
        exposed = open;
        if (day != null) save();
    }

    /**
     * Engine start, after the broker's positions were read. When a trade was open at the last stop and is gone now, its
     * result is unknown and so is what is left of today's limits: no more trades today.
     */
    public synchronized void afterStart(boolean open, Instant now) {
        boolean lost = exposed && !open;
        LocalDate then = day;
        roll(now);
        exposed(open);
        if (!lost) return;
        String what = "an order or trade that was open when the engine stopped is gone now";
        if (day.equals(then)) unknownResult(what, now);
        else warnUnknown(what);
    }

    /** A trade ended and nobody knows its result, so nobody knows what is left of today's limits: the day ends. */
    public synchronized void unknownResult(String what, Instant now) {
        roll(now);
        warnUnknown(what);
        if (ended.isEmpty()) end("UNKNOWN RESULT: " + what);
    }

    private void warnUnknown(String what) {
        log("WARNING: " + what + ". Its result is not in the phase profit of " + usd(phaseProfit)
                + ". Stop the engine, compare with TopstepX and correct phaseProfit in " + file.path());
    }

    /** For the boot summary. */
    public synchronized String status(Instant now, double maxRisk) {
        double win = winLimit(now);
        String blocked = blocked(now);
        return String.format(Locale.ROOT, "COMBINED (model 1: momentum and V7, one position at a time), phase %s, phase profit %s of $%.0f, today %s"
                        + " with limits +$%.0f / -$%.0f, at most %d MNQ and $%.0f risk a trade, state in %s%s",
                settings.phase(), usd(phaseProfit), settings.phaseTarget(), usd(dayPnl), Math.max(0, win), maxDailyLoss, MAX_CONTRACTS, maxRisk,
                file.path(), blocked == null ? "" : ", NO TRADES NOW: " + blocked);
    }

    private static String usd(double v) { return String.format(Locale.ROOT, "%s$%.2f", v < 0 ? "-" : "+", Math.abs(v)); }

    private static void log(String s) { System.out.println("[COMBINED] " + s); }
}
