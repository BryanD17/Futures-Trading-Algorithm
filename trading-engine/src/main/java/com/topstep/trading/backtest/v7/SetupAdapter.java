package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.stdvote.SetupContext;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.TreeMap;

/**
 * The ONE place that turns a strategy signal into a {@link SetupSnapshot}.
 *
 * <p>Package 02 adds {@code StrategySignalEvent.getSnapshot()}. When that method exists its snapshot is
 * used as is, so live and backtest score the same object. Until then the snapshot is built from the
 * public {@link SetupContext}. (Looked up by name because the two packages merge independently; replace
 * with a direct call once 02 is in Main.)
 */
final class SetupAdapter {

    private SetupAdapter() {}

    static SetupSnapshot snapshot(StrategySignalEvent sig, SetupContext ctx, Instant barOpen, int quantity, double tick) {
        try {
            if (sig.getClass().getMethod("getSnapshot").invoke(sig) instanceof SetupSnapshot s) return s;
        } catch (NoSuchMethodException e) {
            // package 02 not merged: build it below
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("StrategySignalEvent.getSnapshot() failed", e);
        }
        return fromContext(sig, ctx, barOpen, quantity, tick);
    }

    /** decisionTime = OPEN stamp of the deciding bar, the engine-wide convention: never later than what was known. */
    static SetupSnapshot fromContext(StrategySignalEvent sig, SetupContext ctx, Instant barOpen, int quantity, double tick) {
        double line = sig.getEntryPrice();
        double far = ctx.pdArrayFarEdge;
        // An order block's entry is its midpoint, a gap's entry is its near edge (PdArrayLocator.entryLevel).
        double near = "OB".equals(ctx.pdArrayKind) ? 2 * line - far : line;
        double oteLow = ctx.ote == null ? Double.NaN : Math.min(ctx.ote.f62(), ctx.ote.f79());
        double oteHigh = ctx.ote == null ? Double.NaN : Math.max(ctx.ote.f62(), ctx.ote.f79());
        return new SetupSnapshot(sig.getSymbol(), sig.getSide(), barOpen, line, sig.getStopPrice(),
                ctx.t1 > 0 ? ctx.t1 : sig.getTargetPrice(), sig.getTargetPrice(),
                Double.isNaN(far) ? line : Math.min(far, near), Double.isNaN(far) ? line : Math.max(far, near),
                oteLow, oteHigh, quantity, features(sig, ctx, barOpen, tick));
    }

    private static Map<String, Double> features(StrategySignalEvent sig, SetupContext ctx, Instant now, double tick) {
        Map<String, Double> f = new TreeMap<>();
        double line = sig.getEntryPrice();
        put(f, "core.raidScore", ctx.raidScore);
        put(f, "core.tier", sig.getTier().getLevel());
        put(f, "core.rrT1", ctx.rrT1);
        put(f, "core.rrFinal", sig.getActualRR());
        put(f, "core.stopTicks", Math.abs(line - sig.getStopPrice()) / tick);
        put(f, "core.primeKillzone", ctx.primeKillzone ? 1 : 0);
        put(f, "core.smtDivergent", "DIVERGENT".equals(ctx.smtState) ? 1 : 0);
        put(f, "core.impulseLegModel", "IMPULSE_LEG".equals(ctx.oteEntryModel) ? 1 : 0);
        put(f, "core.rangeTicks", (ctx.rangeHigh - ctx.rangeLow) / tick);
        put(f, "core.rangePosition", (line - ctx.rangeLow) / (ctx.rangeHigh - ctx.rangeLow));
        put(f, "core.sweepToEntryTicks", Math.abs(line - ctx.sweepExtreme) / tick);
        put(f, "core.zoneTicks", Math.abs(line - ctx.pdArrayFarEdge) / tick);
        put(f, "core.displacementAtr", ctx.impulseDispRangeAtr);
        put(f, "core.displacementBody", ctx.impulseDispBody);
        put(f, "core.minutesSinceDisplacement", minutes(ctx.displacementAt, now));
        put(f, "core.minutesSinceMss", minutes(ctx.mssAt, now));
        return f;
    }

    private static double minutes(Instant from, Instant to) {
        return from == null ? Double.NaN : Duration.between(from, to).toSeconds() / 60.0;
    }

    /** Unknown stays absent (an empty CSV cell), never 0. */
    private static void put(Map<String, Double> f, String name, double v) {
        if (Double.isFinite(v)) f.put(name, v);
    }
}
