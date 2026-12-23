package com.topstep.trading.strategy.momentum;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.event.StrategySignalEvent.SignalType;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.momentum.NoiseAreaMomentum.Decision;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;

/**
 * Turns the decisions of {@link NoiseAreaMomentum} into entry signals and exits for the LIVE engine.
 * It places no order itself: an entry is an ordinary signal that passes the engine's risk checks, an exit
 * is the engine's own flatten.
 *
 * <p>What is held is always read from the engine, so a stop-out, a manual flatten or a position adopted
 * after a restart needs no special case. {@link #onCandle} runs on the MNQ candle thread only;
 * {@link #checkFeed} may run on another one.
 */
public final class MomentumTrader {

    /** What this class needs from the LIVE engine. */
    public interface Engine {
        Instant now();
        /** Started, history replay finished, and a candle with this time stamp is recent. */
        boolean isLive(Instant candleTime);
        /** Signed MNQ contracts the engine manages. */
        int position();
        /** An entry order may still fill. */
        boolean entryResting();
        /** Null when neither the engine nor the broker has a position or order on MNQ, else what is in the way. */
        String busy();
        double riskPerTrade();
        void enter(StrategySignalEvent signal);
        void cancelEntry(String why, Instant candleTime);
        /** @param retry an earlier attempt left the position in place */
        void close(String why, boolean retry);
    }

    public static final String SYMBOL = "MNQ";
    public static final int HISTORY_CALENDAR_DAYS = 35;
    /** Backstop for {@link #CANCEL_AFTER_CANDLES} when no candle arrives. */
    public static final int ENTRY_TTL_MINUTES = 5;

    static final double STOP_SHARE = 0.0045;
    /** Tighter stops than this were never tested. */
    static final double MIN_STOP_SHARE = 0.0030;
    /** The strategy has no target, but a bracket needs one: far enough never to matter. */
    static final double TARGET_SHARE = 0.04;
    /**
     * The entry is a limit this far THROUGH the market, so it fills like a market order with a price cap.
     * A limit at the last price would miss exactly the trades that run away.
     */
    static final int THROUGH_MARKET_TICKS = 8;
    static final int CANCEL_AFTER_CANDLES = 3;
    static final Duration ENTRY_WINDOW = Duration.ofMinutes(5);
    static final Duration FEED_TIMEOUT = Duration.ofMinutes(10);

    private static final double TICK = ContractSpecs.tickSize(SYMBOL);
    private static final double TICK_VALUE = ContractSpecs.tickValue(SYMBOL);

    /** An entry that waits for the engine to be flat. */
    private record Wish(int side, Instant notBefore, Instant until) {}

    private final NoiseAreaMomentum rules = new NoiseAreaMomentum();
    private final Engine engine;
    /** When the last MNQ candle arrived, by the engine's clock. */
    private volatile Instant lastArrival;

    private Wish wish;
    /** Candles since the entry was sent; -1 = none outstanding. */
    private int sentCandles = -1;
    /** Side (+1 / -1) that has to be closed, until the next decision; 0 = none. */
    private int closing;
    private LocalDate blockedDayLogged;

    public MomentumTrader(Engine engine) { this.engine = engine; }

    public void seed(List<Candle> thirtyMinuteBars) { rules.seed(thirtyMinuteBars); }

    /** Every MNQ candle, replayed or live. Only a live one can lead to an order. */
    public void onCandle(Candle c) {
        if (!SYMBOL.equals(c.getSymbol()) || c.isPartial()) return;
        lastArrival = engine.now();
        int held = Integer.signum(engine.position());
        Decision d = rules.onCandle(c, held);
        Instant t = c.getTimestamp();
        if (!engine.isLive(t)) return;
        boolean closedNow = d != null && engine.isLive(d.lastCandle()) && act(d, held, t);
        if (!closedNow) closeWhatIsLeft(t);
        enterOrWait(c);
    }

    /** @return true when a close was sent */
    private boolean act(Decision d, int held, Instant t) {
        wish = null;
        if (d.blocked() != null) {
            LocalDate day = d.at().atZone(NoiseAreaMomentum.NEW_YORK).toLocalDate();
            if (!day.equals(blockedDayLogged)) log(newYork(d.at()) + " NO DECISIONS today: " + d.blocked());
            blockedDayLogged = day;
            return false;
        }
        closing = 0;
        boolean change = d.want() != held;
        String action = !change ? (held == 0 ? "stay flat" : "keep")
                : held == 0 ? "enter" : d.want() == 0 ? "close" : "close, then enter the other side";
        log(String.format(Locale.ROOT, "%s close %.2f | upper %.2f | lower %.2f | vwap %.2f | have %s, want %s -> %s",
                newYork(d.at()), d.close(), d.upper(), d.lower(), d.vwap(), name(held), name(d.want()), action));
        if (!change) return false;
        // After a close the entry waits for a later candle, so that the closing order is done first.
        if (d.want() != 0) wish = new Wish(d.want(), held == 0 ? t : t.plusMillis(1), d.at().plus(ENTRY_WINDOW));
        if (held == 0) return false;
        closing = held;
        engine.close("MOMENTUM exit " + newYork(d.at()) + " ET", false);
        return true;
    }

    /** The close did not go through, or it is past the exit time and no decision came (missing candles, late restart). */
    private void closeWhatIsLeft(Instant t) {
        int held = Integer.signum(engine.position());
        if (held == 0) return;
        if (held == closing) {
            engine.close("MOMENTUM exit, repeated", true);
        } else if (inSession(t.plusSeconds(60), NoiseAreaMomentum.EXIT)) {
            closing = held;
            engine.close("MOMENTUM exit: 15:30 ET has passed", false);
        }
    }

    private void enterOrWait(Candle c) {
        if (sentCandles >= 0 && engine.entryResting()) {
            if (++sentCandles >= CANCEL_AFTER_CANDLES) {
                engine.cancelEntry("not filled after " + CANCEL_AFTER_CANDLES + " candles", c.getTimestamp());
            }
            return;
        }
        sentCandles = -1;
        if (wish == null || c.getTimestamp().isBefore(wish.notBefore)) return;
        String busy = engine.busy();
        if (!engine.now().isBefore(wish.until)) {
            log("no entry: the 5 minutes after the decision are over" + (busy == null ? "" : " (" + busy + ")"));
            wish = null;
        } else if (busy == null) {
            StrategySignalEvent signal = entry(c, wish.side);
            wish = null;
            if (signal == null) return;
            sentCandles = 0;
            engine.enter(signal);
        }
    }

    /** One contract, or null (logged) when the risk budget is too small for a stop the strategy was tested with. */
    private StrategySignalEvent entry(Candle c, int side) {
        double limit = round(c.getClose() + side * THROUGH_MARKET_TICKS * TICK);
        double budget = engine.riskPerTrade();
        double budgetTicks = Math.floor(budget / TICK_VALUE + 1e-9) - 1;   // one tick inside: the risk engine must accept it
        double stopPoints = TICK * Math.min(budgetTicks, Math.floor(limit * STOP_SHARE / TICK + 1e-9));
        if (stopPoints < limit * MIN_STOP_SHARE) {
            log(String.format(Locale.ROOT, "no entry: $%.0f a trade allows a stop of only %.2f points, less than 0.30%% of %.2f"
                    + " (never tested that tight)", budget, stopPoints, limit));
            return null;
        }
        double stop = round(limit - side * stopPoints);
        double target = round(limit * (1 + side * TARGET_SHARE));
        String what = String.format(Locale.ROOT, "MOMENTUM %s 1 %s limit %.2f stop %.2f (%.2f points, $%.2f)",
                name(side), SYMBOL, limit, stop, stopPoints, stopPoints / TICK * TICK_VALUE);
        log("entry: " + what);
        return new StrategySignalEvent(side > 0 ? SignalType.LONG_ENTRY : SignalType.SHORT_ENTRY, SYMBOL,
                side > 0 ? OrderSide.BUY : OrderSide.SELL, limit, stop, target, what, TradeTier.TIER_2, 1,
                Math.abs(target - limit) / stopPoints, new double[0][], false, c.getTimestamp()).from(LiveStrategy.MOMENTUM);
    }

    /**
     * Close a position that nobody watches: no candle for {@link #FEED_TIMEOUT} during the session (dead feed,
     * early close). Repeats at that interval while the position stays.
     */
    public void checkFeed() {
        Instant now = engine.now();
        Instant last = lastArrival;
        if (last == null) {
            lastArrival = now;
            return;
        }
        if (Duration.between(last, now).compareTo(FEED_TIMEOUT) < 0 || !inSession(now, NoiseAreaMomentum.OPEN)
                || engine.position() == 0) return;
        lastArrival = now;
        log("no MNQ candle since " + newYork(last) + " ET: closing the position");
        engine.close("MOMENTUM: no MNQ candle for " + FEED_TIMEOUT.toMinutes() + " minutes", true);
    }

    /** For the boot summary. */
    public String status() {
        int days = rules.daysOfHistory(engine.now());
        String history = days + "/" + NoiseAreaMomentum.HISTORY_DAYS + " days of history";
        return String.format(Locale.ROOT, "MOMENTUM (1 %s, stop 0.45%% of price but at most $%.0f, %s)%s", SYMBOL, engine.riskPerTrade(),
                history, days < NoiseAreaMomentum.HISTORY_DAYS ? " MISSING HISTORY: it will not trade" : "");
    }

    private static boolean inSession(Instant t, LocalTime from) {
        ZonedDateTime ny = t.atZone(NoiseAreaMomentum.NEW_YORK);
        LocalTime time = ny.toLocalTime();
        return ny.getDayOfWeek() != DayOfWeek.SATURDAY && ny.getDayOfWeek() != DayOfWeek.SUNDAY
                && !time.isBefore(from) && time.isBefore(NoiseAreaMomentum.CLOSE);
    }

    private static String newYork(Instant t) {
        return t.atZone(NoiseAreaMomentum.NEW_YORK).toLocalTime().withSecond(0).withNano(0).toString();
    }

    private static String name(int side) { return side > 0 ? "LONG" : side < 0 ? "SHORT" : "FLAT"; }

    private static double round(double price) { return Math.round(price / TICK) * TICK; }

    private static void log(String s) { System.out.println("[MOMENTUM] " + s); }
}
