package com.topstep.trading.strategy.stdvote;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.session.SessionWindow;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import java.util.TreeMap;

/**
 * V7: the one place a {@link SetupSnapshot} is built from a {@link SetupContext}.
 * Advisors, the entry ladder and the backtest all read this object.
 *
 * <p>Core features (absent when unknown): {@code core.raidScore}, {@code core.atr} (detector
 * timeframe), {@code core.rangeTicks} (leg the OTE is drawn on), {@code core.session}
 * ({@link SessionWindow} ordinal), {@code core.primeKillzone}, {@code core.smt} (1 divergent,
 * 0 otherwise), {@code core.minutesSinceSweep}, {@code core.stopTicks}, {@code core.rrT1},
 * {@code core.hourEt} (fractional), {@code core.tier}, {@code core.riskFraction} (share of the
 * normal budget the setup was sized with; 1 for the main machine).
 */
public final class SetupSnapshots {

    public static final String RISK_FRACTION = "core.riskFraction";
    private static final ZoneId ET = ZoneId.of("America/New_York");

    private SetupSnapshots() {}

    /** Null when the signal carries no market time: without it no-look-ahead cannot be guaranteed. */
    public static SetupSnapshot of(SetupContext c, StrategySignalEvent s, double target1, double tickSize) {
        Instant at = s.getCandleTime();
        if (at == null) return null;
        Map<String, Double> f = new TreeMap<>();
        put(f, "core.raidScore", c.raidScore);
        if (c.detectorAtr > 0) put(f, "core.atr", c.detectorAtr);
        put(f, "core.session", sessionOrdinal(c.sessionWindow));
        put(f, "core.primeKillzone", c.primeKillzone ? 1 : 0);
        put(f, "core.smt", "DIVERGENT".equals(c.smtState) ? 1 : 0);
        if (c.sweep != null && c.sweep.getTimestamp() != null) {
            put(f, "core.minutesSinceSweep", Duration.between(c.sweep.getTimestamp(), at).toSeconds() / 60.0);
        }
        double risk = Math.abs(s.getEntryPrice() - s.getStopPrice());
        put(f, "core.stopTicks", risk / tickSize);
        put(f, "core.rrT1", Math.abs(target1 - s.getEntryPrice()) / risk);
        ZonedDateTime et = at.atZone(ET);
        put(f, "core.hourEt", et.getHour() + et.getMinute() / 60.0);
        put(f, "core.tier", s.getTier().getLevel());
        double fraction = 1.0;
        if (!Double.isNaN(c.ctRiskFraction)) fraction = c.ctRiskFraction;
        else if (!Double.isNaN(c.ltfRiskFraction)) fraction = c.ltfRiskFraction;
        put(f, RISK_FRACTION, fraction);

        double oteLow = Double.NaN;
        double oteHigh = Double.NaN;
        if (c.ote != null) {
            oteLow = Math.min(c.ote.f62(), c.ote.f79());
            oteHigh = Math.max(c.ote.f62(), c.ote.f79());
            put(f, "core.rangeTicks", (c.ote.legHigh() - c.ote.legLow()) / tickSize);
        }
        return new SetupSnapshot(s.getSymbol(), s.getSide(), at, s.getEntryPrice(), s.getStopPrice(),
                target1, s.getTargetPrice(), c.pdArrayLow, c.pdArrayHigh, oteLow, oteHigh, s.getQuantity(), f);
    }

    private static double sessionOrdinal(String name) {
        if (name == null) return Double.NaN;
        try {
            return SessionWindow.valueOf(name).ordinal();
        } catch (IllegalArgumentException e) {
            return Double.NaN;   // unknown window name: the feature is simply absent
        }
    }

    private static void put(Map<String, Double> f, String name, double v) {
        if (Double.isFinite(v)) f.put(name, v);
    }
}
