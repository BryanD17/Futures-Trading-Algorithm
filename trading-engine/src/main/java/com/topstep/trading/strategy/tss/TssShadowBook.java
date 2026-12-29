package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;

import java.time.Instant;

/**
 * SHADOW mode: one would-be trade at a time, filled on the live 1-minute candles with the backtest's rules
 * (docs/v7/BACKTEST.md section 4). Every doubt counts against the trade:
 * <ul>
 *   <li>the market entry fills at the next candle's open, one tick worse;</li>
 *   <li>the target needs price one tick through it and fills at its price; a target in the candle that filled the entry
 *       does not count;</li>
 *   <li>the stop fills at the stop or the candle's open, whichever is worse, one tick worse again; stop and target in
 *       one candle = stop;</li>
 *   <li>a close at the market (16:10 flat, maximum hold, day cap) fills at the candle's close, one tick worse.</li>
 * </ul>
 * No order is ever sent from here. Dollars are before fees.
 */
public final class TssShadowBook {

    public enum Exit { TARGET, STOP, TIME }

    /** A market order decided at {@code decidedAt}, waiting for the next candle. */
    public record Pending(int side, Instant decidedAt, String leg) {}

    public record Position(int side, double entry, double stop, double target, Instant openedAt, String leg) {}

    /** A closed shadow trade. */
    public record Result(int side, double entry, double exit, Instant openedAt, Instant closedAt, Exit how, double pnl, String leg) {
        public boolean loss() { return pnl < 0; }
    }

    static final int SLIPPAGE_TICKS = 1;

    private final TssConfig config;
    private final double slip;
    private Pending pending;
    private Position open;

    public TssShadowBook(TssConfig config) {
        this.config = config;
        this.slip = SLIPPAGE_TICKS * TssConfig.TICK;
    }

    /** A decision to enter at the market; the fill comes with the next candle. */
    public void enter(int side, Instant decidedAt, String leg) {
        if (busy()) throw new IllegalStateException("one shadow trade at a time");
        pending = new Pending(side, decidedAt, leg);
    }

    public boolean busy() { return pending != null || open != null; }

    public Pending pending() { return pending; }

    public Position open() { return open; }

    /**
     * The next 1-minute candle: fills the pending entry, then the stop or the target.
     *
     * @return the closed trade, or null while nothing closed
     */
    public Result onCandle(Candle m) {
        boolean filledNow = false;
        if (pending != null) {
            int side = pending.side;
            double entry = m.getOpen() + side * slip;
            open = new Position(side, entry, entry - side * config.stopDistance(), entry + side * config.targetDistance(),
                    m.getTimestamp(), pending.leg);
            pending = null;
            filledNow = true;
        }
        if (open == null) return null;
        int side = open.side;
        boolean stopHit = side > 0 ? m.getLow() <= open.stop : m.getHigh() >= open.stop;
        if (stopHit) {
            // The open of the fill candle is the entry itself, so there the stop fills at the stop.
            double worst = filledNow ? open.stop : side > 0 ? Math.min(open.stop, m.getOpen()) : Math.max(open.stop, m.getOpen());
            return close(worst - side * slip, m.getTimestamp(), Exit.STOP);
        }
        boolean targetHit = side > 0 ? m.getHigh() >= open.target + TssConfig.TICK : m.getLow() <= open.target - TssConfig.TICK;
        if (targetHit && !filledNow) return close(open.target, m.getTimestamp(), Exit.TARGET);
        return null;
    }

    /** Close at the market on this candle (its close, one tick worse). Null when nothing is open. */
    public Result closeNow(Candle m) {
        if (open == null) return null;
        return close(m.getClose() - open.side * slip, m.getTimestamp(), Exit.TIME);
    }

    /** Forget a pending entry that was never filled (the day ended between decision and fill). */
    public void cancelPending() { pending = null; }

    /** $ of the open trade at {@code price}; 0 when flat. */
    public double openPnl(double price) {
        return open == null ? 0 : config.dollars(open.side, open.entry, price);
    }

    /** $ of the open trade at the candle's best price for it (high when long). */
    public double openBest(Candle m) { return open == null ? 0 : openPnl(open.side > 0 ? m.getHigh() : m.getLow()); }

    /** $ of the open trade at the candle's worst price for it. */
    public double openWorst(Candle m) { return open == null ? 0 : openPnl(open.side > 0 ? m.getLow() : m.getHigh()); }

    private Result close(double exit, Instant candleOpen, Exit how) {
        Position p = open;
        open = null;
        return new Result(p.side, p.entry, exit, p.openedAt, candleOpen, how, config.dollars(p.side, p.entry, exit), p.leg);
    }
}
