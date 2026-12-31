package com.topstep.trading.risk;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.strategy.LiveStrategy;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * {@code live.strategy=COMBINED}: how much one trade may risk, when the Topstep trading day ends early, and how far the
 * account is in its phase. Decides and remembers; it sends nothing. The caller closes and cancels when
 * {@link #blocked} gives a reason.
 *
 * <p>The engine books before fees; the broker's books then correct it ({@link PhaseTracker#reconcile}). The day rolls at 17:00 Chicago time. Every
 * booking is written to disk at once, so a restart neither re-opens an ended day nor forgets the phase profit.
 *
 * <p>V8: the day and phase logic lives in {@link PhaseTracker}, shared with every strategy; this class keeps the
 * Model 1 size rule and its public API and delegates the rest.
 */
public final class CombinedLimits {

    public enum Phase {
        EVAL, FUNDED;

        PhaseTracker.Phase tracker() { return this == EVAL ? PhaseTracker.Phase.EVAL : PhaseTracker.Phase.FUNDED; }

        public static Phase of(PhaseTracker.Phase p) { return p == PhaseTracker.Phase.EVAL ? EVAL : FUNDED; }
    }

    public static final String STATE_FILE = "combined.state";
    /** The scale of the backtest: MNQ, and $2 a point for one contract. */
    public static final int MAX_CONTRACTS = 5;
    public static final double POINT_VALUE = 2.0;
    public static final double MOMENTUM_STOP_POINTS = 55;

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
            return fromConfig(phase, accountDailyLoss);
        }

        /** V8: the same limits for an account whose phase the registry decided. */
        public static Settings fromConfig(Phase phase, double accountDailyLoss) {
            // All are read, so that a typo in the other phase's key shows up today and not on the day of the switch.
            double risk = dollars("combined.maxRiskPerTrade", 550);
            double win = dollars("combined.eval.maxDailyWin", 1550);
            double evalLoss = loss("combined.eval.maxDailyLoss", 1000, risk, accountDailyLoss);
            double fundedLoss = loss("combined.funded.maxDailyLoss", 700, risk, accountDailyLoss);
            double target = dollars("combined.phaseTarget", 3000);
            boolean eval = phase == Phase.EVAL;
            return new Settings(phase, risk, eval ? win : Double.POSITIVE_INFINITY, eval ? evalLoss : fundedLoss, target);
        }

        /** The part the {@link PhaseTracker} needs. */
        public PhaseTracker.Limits limits() {
            return new PhaseTracker.Limits(phase.tracker(), maxDailyWin, maxDailyLoss, phaseTarget);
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
    private final PhaseTracker tracker;

    /** @param onNewDay told the new trading day, before anything of it is counted */
    public CombinedLimits(Settings settings, Path stateFile, Consumer<LocalDate> onNewDay) {
        this(settings, stateFile, onNewDay, "account.phase");
    }

    /** V8: an account of the registry names its own phase key ({@code accounts.B.phase}) in the end-of-phase message. */
    public CombinedLimits(Settings settings, Path stateFile, Consumer<LocalDate> onNewDay, String phaseKey) {
        this.settings = settings;
        this.tracker = new PhaseTracker("COMBINED", phaseKey, settings.limits(), stateFile, onNewDay);
    }

    // ── size ────────────────────────────────────────────────────────────

    /** MNQ contracts for this stop, 0 when not even one fits. */
    public static int contracts(double stopPoints, double maxRisk) {
        if (!(stopPoints > 0) || !(maxRisk > 0)) return 0;
        return (int) Math.min(MAX_CONTRACTS, Math.floor(maxRisk / (POINT_VALUE * stopPoints) + 1e-9));
    }

    public Settings settings() { return settings; }

    /** V8: the day and phase state behind this object, for the fleet read-outs. */
    public PhaseTracker tracker() { return tracker; }

    /** The dashboard may lower the daily loss limit, never raise it. */
    public void tightenDailyLoss(double dollars) { tracker.tightenDailyLoss(dollars); }

    // ── the day ─────────────────────────────────────────────────────────

    /** $ at which today ends as a win: the phase's cap, or less when the phase target is closer. */
    public double winLimit(Instant now) { return tracker.winLimit(now); }

    /** A closed trade, or a part of one. */
    public void booked(double pnl, Instant now) { tracker.booked(pnl, now); }

    /**
     * Ends the day when it has reached a limit.
     *
     * @param openBest  $ of the open position at the best price of the last minute, {@code openWorst} at the worst
     * @return why no trade may be open or opened now, null while trading goes on
     */
    public String check(Instant now, double openBest, double openWorst) { return tracker.check(now, openBest, openWorst); }

    /** Why nothing may be open or opened now, null while trading goes on. */
    public String blocked(Instant now) { return tracker.blocked(now); }

    // ── the open trade ──────────────────────────────────────────────────

    /** An entry of {@code strategy} is about to be sent. */
    public void opening(LiveStrategy strategy) { tracker.opening(strategy.name()); }

    /** Who opened the latest trade; null when unknown or not a strategy of this engine. */
    public LiveStrategy owner() {
        String o = tracker.owner();
        if (o == null) return null;
        for (LiveStrategy s : LiveStrategy.values()) if (s.name().equals(o)) return s;
        return null;
    }

    /** @param open an order rests, a trade is open, or a close is not booked yet */
    public void exposed(boolean open) { tracker.exposed(open); }

    /**
     * Engine start, after the broker's positions were read. When a trade was open at the last stop and is gone now, its
     * result is unknown and so is what is left of today's limits: no more trades today.
     */
    public void afterStart(boolean open, Instant now) { tracker.afterStart(open, now); }

    /** A trade ended and nobody knows its result, so nobody knows what is left of today's limits: the day ends. */
    public void unknownResult(String what, Instant now) { tracker.unknownResult(what, now); }

    /** For the boot summary. */
    public String status(Instant now, double maxRisk) {
        PhaseTracker.Snapshot s = tracker.snapshot(now);
        String blocked = tracker.blocked(now);
        return String.format(Locale.ROOT, "COMBINED (model 1: momentum and V7, one position at a time), phase %s, phase profit %s of $%.0f, today %s"
                        + " with limits +$%.0f / -$%.0f, at most %d MNQ and $%.0f risk a trade, state in %s%s",
                settings.phase(), PhaseTracker.usd(s.phaseProfit()), settings.phaseTarget(), PhaseTracker.usd(s.dayPnl()),
                Math.max(0, s.winLimit()), s.maxDailyLoss(), MAX_CONTRACTS, maxRisk, tracker.path(),
                blocked == null ? "" : ", NO TRADES NOW: " + blocked);
    }
}
