package com.topstep.trading.strategy.momentum;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.ContractSpecs;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.event.StrategySignalEvent.SignalType;
import com.topstep.trading.risk.CombinedLimits;
import com.topstep.trading.risk.DayStateFile;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.TradingSessionCalendar;
import com.topstep.trading.strategy.UsMarketHolidays;
import com.topstep.trading.strategy.momentum.NoiseAreaMomentum.Decision;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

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
        /** Signed MNQ contracts of this strategy (those of another one do not count). */
        int position();
        /** An entry order of this strategy may still fill. */
        boolean entryResting();
        /** Null when neither the engine nor the broker has a position or order on MNQ, else what is in the way. */
        String busy();
        /** COMBINED: the trade or order of the other strategy that has the account now, else null. */
        default String otherTrade() { return null; }
        /** COMBINED: the shared daily limits or the phase allow no more trades. */
        default boolean stopped() { return false; }
        double riskPerTrade();
        /** Average entry price of {@link #position()}; meaningless when that is 0. */
        double entryPrice();
        /** Booked P&L in $ since the engine started. */
        double realizedPnl();
        void enter(StrategySignalEvent signal);
        void cancelEntry(String why, Instant candleTime);
        /** Close every position. When that fails, the position and its stop are still there and it may be called again. */
        void close(String why);
        /** V8: a row for the dashboard's gate table and the fleet's strategy tile (one per half-hour decision). */
        default void telemetry(com.topstep.trading.event.GateDecisionEvent event) { }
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

    /** COMBINED: up to 5 contracts with a stop at a fixed distance, instead of 1 at a share of the price. */
    private final boolean combined;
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
    private LocalDate holidayLogged;

    // ── what ends the day early: profit lock and daily profit stop ──
    private final boolean lockEnabled;
    /** $ of the day's result at which it ends; 0 = never. */
    private final double maxDailyProfit;
    /** The session these fields belong to. */
    private LocalDate day;
    /** Booked P&L when {@link #day} started. */
    private double realizedAtStart;
    /** Null = off for {@link #day}. */
    private ProfitLock lock;
    private boolean doneForDay;
    /** Today's result in R of the trades before the latest one. */
    private double earlierR;
    /** $ the latest trade risks, and the booked P&L when it was sent. */
    private double riskUsd;
    private double realizedBefore;

    /** Survives a restart; null = nothing to remember (COMBINED keeps its own state). */
    private final DayStateFile file;
    /** What {@link #file} held at the start, until the first day has begun. */
    private Map<String, String> saved = Map.of();

    /** {@code live.strategy=COMBINED}: when the day ends is decided outside, for both strategies together. */
    public static MomentumTrader forCombined(Engine engine) { return new MomentumTrader(engine, false, 0, null, true); }

    /**
     * @param profitLock     {@code momentum.profitLock}
     * @param maxDailyProfit {@code momentum.maxDailyProfit} in $, before fees (the engine does not track them); 0 = off
     * @param state          where the day is remembered across a restart
     */
    public MomentumTrader(Engine engine, boolean profitLock, double maxDailyProfit, java.nio.file.Path state) {
        this(engine, profitLock, maxDailyProfit, new DayStateFile(state), false);
    }

    private MomentumTrader(Engine engine, boolean profitLock, double maxDailyProfit, DayStateFile file, boolean combined) {
        this.engine = engine;
        this.combined = combined;
        this.file = file;
        this.lockEnabled = profitLock;
        this.maxDailyProfit = maxDailyProfit > 0 ? maxDailyProfit : 0;
        if (lockEnabled || this.maxDailyProfit > 0) saved = file.load();
    }

    public void seed(List<Candle> thirtyMinuteBars) { rules.seed(thirtyMinuteBars); }

    /** Every MNQ candle, replayed or live. Only a live one can lead to an order. */
    public synchronized void onCandle(Candle c) {
        if (!SYMBOL.equals(c.getSymbol()) || c.isPartial()) return;
        lastArrival = engine.now();
        int held = Integer.signum(engine.position());
        Decision d = rules.onCandle(c, held);
        Instant t = c.getTimestamp();
        if (!engine.isLive(t)) return;
        if (isHoliday(t)) return;
        if (closedByDailyLimit(c, held, d != null)) return;
        boolean closedNow = d != null && engine.isLive(d.lastCandle()) && act(d, held, t);
        if (!closedNow) closeWhatIsLeft(t);
        enterOrWait(c);
        saveDay();
    }

    /** No trades on holidays and early-close days; whatever is open is closed at the first candle. */
    private boolean isHoliday(Instant t) {
        LocalDate session = TradingSessionCalendar.sessionDate(t);
        String name = UsMarketHolidays.nameOf(session);
        if (name == null) return false;
        if (!session.equals(holidayLogged)) log("no trades on " + session + ": " + name);
        holidayLogged = session;
        wish = null;
        if (engine.position() != 0) engine.close("MOMENTUM: open on a holiday (" + name + ")");
        return true;
    }

    /**
     * Profit lock and daily profit stop. Runs before the decision of the same candle, while a position that is about to
     * be closed still counts as open.
     *
     * @return true when a close was sent
     */
    private boolean closedByDailyLimit(Candle c, int held, boolean barCompleted) {
        if ((!lockEnabled && maxDailyProfit == 0) || !inSession(c.getTimestamp(), NoiseAreaMomentum.OPEN)) return false;
        ZonedDateTime t = c.getTimestamp().atZone(NoiseAreaMomentum.NEW_YORK);
        if (!t.toLocalDate().equals(day)) startDay(t);
        if (doneForDay) return false;
        double best = held > 0 ? c.getHigh() : c.getLow(), worst = held > 0 ? c.getLow() : c.getHigh();
        String why = profitStop(held, best);
        if (why == null) why = profitLock(held, best, worst, c.getClose(), barCompleted);
        if (why == null) return false;
        doneForDay = true;
        saveDay();   // before the close: a crash now must not re-open the day
        wish = null;
        log(why + ": no more trades today");
        if (engine.entryResting()) engine.cancelEntry("the day has ended", c.getTimestamp());
        if (held == 0) return false;
        closing = held;
        engine.close("MOMENTUM " + why);
        return true;
    }

    /** Checked on every candle: it was tested as a touch, not at half hours. */
    private String profitStop(int held, double best) {
        double usd = engine.realizedPnl() - realizedAtStart + openUsd(held, best);
        return maxDailyProfit == 0 || usd < maxDailyProfit ? null
                : String.format(Locale.ROOT, "DAILY PROFIT STOP: the day was up $%.2f, limit $%.2f", usd, maxDailyProfit);
    }

    private String profitLock(int held, double best, double worst, double close, boolean barCompleted) {
        if (lock == null) return null;
        double before = lock.floor();
        // Flat, the result cannot fall; it is looked at when the bar completes, when the last close is booked for sure.
        boolean hit = held != 0 && lock.touched(dayR(held, worst));
        lock.saw(dayR(held, best));
        if (!hit && barCompleted) hit = lock.barCompleted(dayR(held, close));
        if (lock.floor() != before && !Double.isNaN(lock.floor())) {
            log(String.format(Locale.ROOT, "PROFIT LOCK: the day ends if its result falls to %.2f R", lock.floor()));
        }
        return hit ? String.format(Locale.ROOT, "PROFIT LOCK hit at %.2f R", lock.floor()) : null;
    }

    /** A start after the first decision of the day may have missed trades: the lock stays off until tomorrow, the stop counts from now. */
    private void startDay(ZonedDateTime firstCandle) {
        day = firstCandle.toLocalDate();
        doneForDay = false;
        earlierR = 0;
        riskUsd = 0;
        realizedBefore = realizedAtStart = engine.realizedPnl();
        if (restoreDay()) return;
        boolean complete = firstCandle.toLocalTime().isBefore(NoiseAreaMomentum.OPEN.plusMinutes(30));
        lock = lockEnabled && complete ? new ProfitLock() : null;
        if (complete) return;
        String late = "the engine started after 10:00 ET and does not know the day's earlier trades";
        if (lockEnabled) log("PROFIT LOCK off today: " + late);
        if (maxDailyProfit > 0) log("DAILY PROFIT STOP counts from now on: " + late);
    }

    /** @return true when the file knows {@link #day}: the engine was restarted during it */
    private boolean restoreDay() {
        Map<String, String> m = saved;
        saved = Map.of();
        if (m.isEmpty()) return false;
        try {
            if (!LocalDate.parse(m.getOrDefault("day", "")).equals(day)) return false;
            double realized = DayStateFile.number(m, "realized"), before = DayStateFile.number(m, "earlierR");
            double risk = DayStateFile.number(m, "riskUsd"), latest = DayStateFile.number(m, "latestTrade");
            boolean done = DayStateFile.flag(m, "done"), locked = DayStateFile.flag(m, "lock");
            double best = locked ? DayStateFile.number(m, "best") : 0;
            double floor = m.containsKey("floor") ? DayStateFile.number(m, "floor") : Double.NaN;
            realizedAtStart -= realized;
            realizedBefore -= latest;
            earlierR = before;
            riskUsd = risk;
            doneForDay = done;
            lock = lockEnabled && locked ? new ProfitLock(best, floor) : null;
            log(String.format(Locale.ROOT, "restarted during the day: $%.2f booked today so far, %s%s", realized,
                    done ? "the day HAS ENDED: no more trades" : "the day goes on",
                    lockEnabled && lock == null ? ", PROFIT LOCK off today" : ""));
            return true;
        } catch (RuntimeException e) {
            file.discard(e.getMessage());
            return false;
        }
    }

    /** After every candle, and once more when the engine stops. */
    public synchronized void saveDay() {
        if (day == null || (!lockEnabled && maxDailyProfit == 0)) return;
        Map<String, String> m = new TreeMap<>();
        m.put("day", day.toString());
        m.put("done", String.valueOf(doneForDay));
        m.put("realized", String.valueOf(engine.realizedPnl() - realizedAtStart));
        m.put("latestTrade", String.valueOf(engine.realizedPnl() - realizedBefore));
        m.put("earlierR", String.valueOf(earlierR));
        m.put("riskUsd", String.valueOf(riskUsd));
        m.put("lock", String.valueOf(lock != null));
        if (lock != null) m.put("best", String.valueOf(lock.best()));
        if (lock != null && !Double.isNaN(lock.floor())) m.put("floor", String.valueOf(lock.floor()));
        file.save(m);
    }

    private boolean dayEnded(Instant t) {
        return engine.stopped() || doneForDay && t.atZone(NoiseAreaMomentum.NEW_YORK).toLocalDate().equals(day);
    }

    /** Today's result in R with the open position valued at {@code price}. */
    private double dayR(int held, double price) {
        return earlierR + (riskUsd > 0 ? (engine.realizedPnl() - realizedBefore + openUsd(held, price)) / riskUsd : 0);
    }

    /** One contract, valued at {@code price}. */
    private double openUsd(int held, double price) {
        return held == 0 ? 0 : held * (price - engine.entryPrice()) / TICK * TICK_VALUE;
    }

    /** @return true when a close was sent */
    private boolean act(Decision d, int held, Instant t) {
        wish = null;
        if (d.blocked() != null) {
            LocalDate today = d.at().atZone(NoiseAreaMomentum.NEW_YORK).toLocalDate();
            if (!today.equals(blockedDayLogged)) log(newYork(d.at()) + " NO DECISIONS today: " + d.blocked());
            blockedDayLogged = today;
            return false;
        }
        closing = 0;
        int want = dayEnded(t) ? 0 : d.want();
        boolean change = want != held;
        String other = held == 0 && want != 0 ? engine.otherTrade() : null;
        String action = !change ? (held == 0 ? "stay flat" : "keep")
                : other != null ? "SKIPPED: " + other
                : held == 0 ? "enter" : want == 0 ? "close" : "close, then enter the other side";
        String line = String.format(Locale.ROOT, "%s close %.2f | upper %.2f | lower %.2f | vwap %.2f | have %s, want %s -> %s",
                newYork(d.at()), d.close(), d.upper(), d.lower(), d.vwap(), name(held), name(want), action);
        log(line);
        engine.telemetry(new com.topstep.trading.event.GateDecisionEvent(SYMBOL, d.at(), com.topstep.trading.event.EngineTelemetry.sessionOf(d.at()),
                "MOMENTUM", "MM_DECISION", "MOMENTUM " + line, d.close(), want));
        if (!change || other != null) return false;
        // After a close the entry waits for a later candle, so that the closing order is done first.
        if (want != 0) wish = new Wish(want, held == 0 ? t : t.plusMillis(1), d.at().plus(ENTRY_WINDOW));
        if (held == 0) return false;
        closing = held;
        engine.close("MOMENTUM exit " + newYork(d.at()) + " ET");
        return true;
    }

    /** The close did not go through, the day has ended, or it is past the exit time and no decision came (missing candles, late restart). */
    private void closeWhatIsLeft(Instant t) {
        int held = Integer.signum(engine.position());
        if (held == 0) return;
        if (held == closing || dayEnded(t)) {
            engine.close("MOMENTUM exit, repeated");
        } else if (inSession(t.plusSeconds(60), NoiseAreaMomentum.EXIT)) {
            closing = held;
            engine.close("MOMENTUM exit: 15:30 ET has passed");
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
        String other = engine.stopped() ? "no more trades today" : engine.otherTrade();
        if (other != null) {
            log("no entry: " + other);
            wish = null;
            return;
        }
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

    /** Null (logged) when the risk budget is too small for a stop the strategy was tested with. */
    private StrategySignalEvent entry(Candle c, int side) {
        double limit = round(c.getClose() + side * THROUGH_MARKET_TICKS * TICK);
        double budget = engine.riskPerTrade();
        int contracts = combined ? CombinedLimits.contracts(CombinedLimits.MOMENTUM_STOP_POINTS, budget) : 1;
        if (contracts < 1) {
            log(String.format(Locale.ROOT, "no entry: $%.0f a trade is not enough for one contract with a stop of %.0f points",
                    budget, CombinedLimits.MOMENTUM_STOP_POINTS));
            return null;
        }
        double budgetTicks = Math.floor(budget / TICK_VALUE + 1e-9) - 1;   // one tick inside: the risk engine must accept it
        double stopPoints = combined ? CombinedLimits.MOMENTUM_STOP_POINTS : TICK * Math.min(budgetTicks, Math.floor(limit * STOP_SHARE / TICK + 1e-9));
        if (!combined && stopPoints < limit * MIN_STOP_SHARE) {
            log(String.format(Locale.ROOT, "no entry: $%.0f a trade allows a stop of only %.2f points, less than 0.30%% of %.2f"
                    + " (never tested that tight)", budget, stopPoints, limit));
            return null;
        }
        double stop = round(limit - side * stopPoints);
        double target = round(limit * (1 + side * TARGET_SHARE));
        earlierR = dayR(0, 0);
        realizedBefore = engine.realizedPnl();
        riskUsd = contracts * stopPoints / TICK * TICK_VALUE;
        String what = String.format(Locale.ROOT, "MOMENTUM %s %d %s limit %.2f stop %.2f (%.2f points, $%.2f)",
                name(side), contracts, SYMBOL, limit, stop, stopPoints, riskUsd);
        log("entry: " + what);
        return new StrategySignalEvent(side > 0 ? SignalType.LONG_ENTRY : SignalType.SHORT_ENTRY, SYMBOL,
                side > 0 ? OrderSide.BUY : OrderSide.SELL, limit, stop, target, what, TradeTier.TIER_2, contracts,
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
        engine.close("MOMENTUM: no MNQ candle for " + FEED_TIMEOUT.toMinutes() + " minutes");
    }

    /** For the boot summary. */
    public String status() {
        return String.format(Locale.ROOT, "MOMENTUM (1 %s, stop 0.45%% of price but at most $%.0f, profit lock %s, daily profit stop %s, %s", SYMBOL,
                engine.riskPerTrade(), lockEnabled ? "on" : "off",
                maxDailyProfit > 0 ? String.format(Locale.ROOT, "$%.0f", maxDailyProfit) : "off", history());
    }

    /** "14/14 days of history)" and what keeps it from trading; a text with MISSING means that it cannot. */
    public String history() {
        int days = rules.daysOfHistory(engine.now());
        String history = days + "/" + NoiseAreaMomentum.HISTORY_DAYS + " days of history";
        LocalDate next = nextSession(engine.now());
        String holiday = UsMarketHolidays.nameOf(next);
        return String.format(Locale.ROOT, "%s)%s%s", history,
                holiday == null ? "" : " NO TRADES on " + next + ": " + holiday,
                days < NoiseAreaMomentum.HISTORY_DAYS ? " MISSING HISTORY: it will not trade" : "");
    }

    /** The session under way or the next one. */
    private static LocalDate nextSession(Instant now) {
        ZonedDateTime t = now.atZone(NoiseAreaMomentum.NEW_YORK);
        LocalDate d = t.toLocalTime().isBefore(NoiseAreaMomentum.CLOSE) ? t.toLocalDate() : t.toLocalDate().plusDays(1);
        while (d.getDayOfWeek().getValue() > 5) d = d.plusDays(1);
        return d;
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
