package com.topstep.trading.strategy.tss;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.RiskLimits;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Every {@code tss.*} key (docs/v8/TSS.md), read once at boot and checked. Like the COMBINED limits an unreadable value
 * is an error, not a default: these numbers size real orders.
 *
 * <p>Dollars are primary: {@code tss.targetDollars} and {@code tss.stopDollars} are per trade, and the price distances
 * follow from {@code tss.contracts} at $2 a point (MNQ), rounded to the tick. The boot line shows both.
 *
 * @param maxDailyProfit  $ before fees, open trade included, at which the day ends; 0 = off
 * @param stopAfterLosses losing trades after which the day ends; 0 = never
 * @param maxHoldMinutes  0 = hold to target or stop (and the 16:10 flat)
 * @param maxDailyLoss    $ lost, open trade included, at which the day ends; 0 = off (the account's own limits still apply)
 */
public record TssConfig(List<TssWindow> windows, int legsPerWindow, TssDirection direction, int contracts,
                        double targetDollars, double stopDollars, double maxDailyProfit, int stopAfterLosses,
                        int maxHoldMinutes, double maxDailyLoss, Mode mode) {

    /** SHADOW: every would-be trade is simulated and booked, no order is sent. LIVE: orders go to the broker. */
    public enum Mode { SHADOW, LIVE }

    public static final String SYMBOL = "MNQ";
    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    public static final double POINT_VALUE = 2.0;
    public static final double TICK = ContractSpecs.tickSize(SYMBOL);
    public static final int LEG_MINUTES = 15;
    public static final int CANDLE_MINUTES = 5;
    /** Whatever is still open is closed from here on (New York). */
    public static final LocalTime FLAT_BY = LocalTime.of(16, 10);
    /** No leg decides at or after this time: it would be closed minutes later by the flat. */
    public static final LocalTime LAST_DECISION = LocalTime.of(16, 0);
    public static final int MAX_CONTRACTS = 50;
    public static final int MAX_LEGS = 6;

    public TssConfig {
        windows = List.copyOf(windows);
        if (windows.isEmpty()) throw new IllegalStateException("tss.windows must name at least one window");
        if (legsPerWindow < 1 || legsPerWindow > MAX_LEGS) throw new IllegalStateException("tss.legsPerWindow=" + legsPerWindow + " must be 1 to " + MAX_LEGS);
        if (contracts < 1 || contracts > MAX_CONTRACTS) throw new IllegalStateException("tss.contracts=" + contracts + " must be 1 to " + MAX_CONTRACTS);
        if (!(targetDollars > 0)) throw new IllegalStateException("tss.targetDollars must be above 0");
        if (!(stopDollars > 0)) throw new IllegalStateException("tss.stopDollars must be above 0");
        if (maxDailyProfit < 0) throw new IllegalStateException("tss.maxDailyProfit must be 0 (off) or above");
        if (stopAfterLosses < 0) throw new IllegalStateException("tss.stopAfterLosses must be 0 (never) or above");
        if (maxHoldMinutes < 0) throw new IllegalStateException("tss.maxHoldMinutes must be 0 (hold to target or stop) or above");
        if (maxDailyLoss < 0) throw new IllegalStateException("tss.maxDailyLoss must be 0 (off) or above");
        if (ticks(targetDollars, contracts) < 1) throw new IllegalStateException(String.format(Locale.ROOT,
                "tss.targetDollars=%.2f is less than one tick with %d contracts ($%.2f)", targetDollars, contracts, contracts * TICK * POINT_VALUE));
        if (ticks(stopDollars, contracts) < 1) throw new IllegalStateException(String.format(Locale.ROOT,
                "tss.stopDollars=%.2f is less than one tick with %d contracts ($%.2f)", stopDollars, contracts, contracts * TICK * POINT_VALUE));
    }

    /** The tested defaults: 20 MNQ, $500 target, $1,667 stop, Asia and London opens, one loss ends the day, SHADOW. */
    public static TssConfig defaults() {
        return new TssConfig(List.of(TssWindow.ASIA_OPEN, TssWindow.LONDON_OPEN), 3, TssDirection.WINDOW_TREND, 20,
                500, 1667, 1500, 1, 0, 0, Mode.SHADOW);
    }

    /** From {@link EngineConfig}; every key is read so that a typo shows up at boot. */
    public static TssConfig fromConfig() {
        EngineConfig c = EngineConfig.current();
        TssConfig d = defaults();
        return new TssConfig(
                TssWindow.parse(c.getString("tss.windows", "ASIA_OPEN,LONDON_OPEN")),
                integer(c, "tss.legsPerWindow", d.legsPerWindow),
                enumValue(c, "tss.direction", TssDirection.values(), d.direction),
                integer(c, "tss.contracts", d.contracts),
                number(c, "tss.targetDollars", d.targetDollars),
                number(c, "tss.stopDollars", d.stopDollars),
                number(c, "tss.maxDailyProfit", d.maxDailyProfit),
                integer(c, "tss.stopAfterLosses", d.stopAfterLosses),
                integer(c, "tss.maxHoldMinutes", d.maxHoldMinutes),
                number(c, "tss.maxDailyLoss", d.maxDailyLoss),
                enumValue(c, "tss.mode", Mode.values(), d.mode));
    }

    // ── derived distances ──

    /** Whole ticks of one contract that {@code dollars} buys with {@code contracts}, rounded to the nearest tick. */
    static long ticks(double dollars, int contracts) {
        return Math.round(dollars / (contracts * TICK * POINT_VALUE));
    }

    /** Price distance to the target, a whole number of ticks. */
    public double targetDistance() { return ticks(targetDollars, contracts) * TICK; }

    /** Price distance to the stop, a whole number of ticks. */
    public double stopDistance() { return ticks(stopDollars, contracts) * TICK; }

    /** $ one trade risks at the stop (the rounded distance), before fees. */
    public double riskDollars() { return stopDistance() * contracts * POINT_VALUE; }

    /** $ one trade makes at the target (the rounded distance), before fees. */
    public double rewardDollars() { return targetDistance() * contracts * POINT_VALUE; }

    /** Signed $ of {@code contracts} between two prices. */
    public double dollars(int side, double entry, double exit) { return side * (exit - entry) * contracts * POINT_VALUE; }

    public boolean shadow() { return mode == Mode.SHADOW; }

    /**
     * The engine's risk limits for a LIVE TSS account: the trade is sized here (contracts and stop), so the per-trade
     * budget and the contract caps follow this config, and the R:R floor is off (TSS's target is smaller than its stop
     * by design). The daily loss, maximum loss and flatten rules of {@code base} stay. SHADOW returns {@code base}.
     *
     * @throws IllegalStateException in LIVE when one stop risks more than the account's daily loss limit: the risk engine
     *                               would refuse every entry, so the start stops with the reason instead
     */
    public RiskLimits riskLimits(RiskLimits base) {
        if (shadow()) return base;
        if (riskDollars() > base.getMaxDailyLoss()) {
            throw new IllegalStateException(String.format(Locale.ROOT, "tss.mode=LIVE: one stop risks $%.0f (%d MNQ x %.2f points), more than the"
                    + " account's daily loss limit of $%.0f that this engine enforces; lower tss.stopDollars (and tss.contracts with it, to keep the %.2f points), or run tss.mode=SHADOW",
                    riskDollars(), contracts, stopDistance(), base.getMaxDailyLoss(), stopDistance()));
        }
        return base.toBuilder()
                .riskPerTrade(riskDollars())
                .maxContracts(contracts)
                .maxTotalContracts(Math.max(base.getMaxTotalContracts(), contracts))
                .rrFloor(0)
                .build();
    }

    /** For the boot summary: {@code TSS (20 MNQ, target $500 / stop $1,667 a trade, windows ASIA_OPEN+LONDON_OPEN, mode SHADOW, day cap $1,500, stops after 1 loss)}. */
    public String summary() {
        return String.format(Locale.ROOT, "TSS (%d %s, target $%,.0f / stop $%,.0f a trade, windows %s, mode %s, day cap %s, stops after %s)",
                contracts, SYMBOL, targetDollars, stopDollars,
                windows.stream().map(Enum::name).collect(Collectors.joining("+")), mode,
                maxDailyProfit > 0 ? String.format(Locale.ROOT, "$%,.0f", maxDailyProfit) : "off",
                stopAfterLosses == 0 ? "no loss count" : stopAfterLosses == 1 ? "1 loss" : stopAfterLosses + " losses");
    }

    // ── strict readers ──

    private static double number(EngineConfig c, String key, double byDefault) {
        String raw = c.getRaw(key);
        if (raw == null || raw.isBlank()) return byDefault;
        try {
            double v = Double.parseDouble(raw.trim());
            if (!Double.isFinite(v)) throw new NumberFormatException();
            return v;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + "='" + raw + "' is not a number");
        }
    }

    private static int integer(EngineConfig c, String key, int byDefault) {
        String raw = c.getRaw(key);
        if (raw == null || raw.isBlank()) return byDefault;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(key + "='" + raw + "' is not a whole number");
        }
    }

    private static <E extends Enum<E>> E enumValue(EngineConfig c, String key, E[] values, E byDefault) {
        String raw = c.getRaw(key);
        if (raw == null || raw.isBlank()) return byDefault;
        return Arrays.stream(values).filter(v -> v.name().equalsIgnoreCase(raw.trim())).findFirst()
                .orElseThrow(() -> new IllegalStateException(key + "='" + raw + "' is not one of " + Arrays.toString(values)));
    }
}
