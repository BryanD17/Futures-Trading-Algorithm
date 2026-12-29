package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.Trade;
import com.topstep.trading.event.EngineTelemetry;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.event.StrategySignalEvent.SignalType;
import com.topstep.trading.risk.DayStateFile;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.tss.TssScheduler.Leg;
import com.topstep.trading.strategy.tss.TssShadowBook.Result;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Tri-Session Scalp for one account (docs/v8/TSS.md): at fixed clock times it enters at the market with a bracket,
 * holds to the target or the stop, and keeps the day's books. Like {@link com.topstep.trading.strategy.momentum.MomentumTrader}
 * it places no order itself: a LIVE entry is a signal the engine's risk checks see, an exit is the engine's flatten. In
 * SHADOW mode nothing is sent and {@link TssShadowBook} fills the trade on the live candles instead.
 *
 * <p>{@link #onCandle} runs on the MNQ candle thread only; {@link #tick} may run on another one.
 */
public final class TssTrader {

    /** What this class needs from the LIVE engine; the same view {@code MomentumTrader} gets. */
    public interface Engine {
        Instant now();
        /** Started, history replay finished, and a candle with this time stamp is recent. */
        boolean isLive(Instant candleTime);
        /** Signed MNQ contracts the engine holds. */
        int position();
        /** An entry order may still fill. */
        boolean entryResting();
        /** Null when neither the engine nor the broker has a position or order on MNQ, else what is in the way. */
        String busy();
        /** Average entry price of {@link #position()}; meaningless when that is 0. */
        double entryPrice();
        /** Booked P&L in $ since the engine started. */
        double realizedPnl();
        void enter(StrategySignalEvent signal);
        void cancelEntry(String why, Instant candleTime);
        /** Close every position. When that fails, the position and its stop are still there and it may be called again. */
        void close(String why);
        /** A row for the dashboard's gate table. */
        default void telemetry(GateDecisionEvent event) { EngineTelemetry.record(event); }
    }

    public static final String SYMBOL = TssConfig.SYMBOL;
    /** Backstop for {@link #CANCEL_AFTER_CANDLES} when no candle arrives. */
    public static final int ENTRY_TTL_MINUTES = 5;
    /** The entry is a limit this far THROUGH the market, so it fills like a market order with a price cap. */
    static final int THROUGH_MARKET_TICKS = 8;
    /** A scalp that fills minutes late is another trade. */
    static final int CANCEL_AFTER_CANDLES = 2;
    static final Duration FEED_TIMEOUT = Duration.ofMinutes(10);
    static final String STATE_PREFIX = "tss.";
    /** 18:00 New York: the next Topstep trading day begins. */
    static final LocalTime SESSION_OPEN = LocalTime.of(18, 0);
    static final String PHASE_PREFIX = "phase.";
    private static final String CSV_HEADER = "mode,account,day,leg,side,contracts,entryTime,entryPrice,exitTime,exitPrice,how,pnl,dayPnl";
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    private final Engine engine;
    private final TssConfig config;
    private final TssScheduler scheduler;
    private final TssEntryGate gate;
    private final TssPhaseTracker phase;
    private final String accountKey;
    private final DayStateFile file;
    private final Path tradesCsv;
    /** Null in LIVE mode. */
    private final TssShadowBook shadow;
    private final List<Trade> journal = new ArrayList<>();
    private volatile Instant lastArrival;

    // ── bars of the session being watched (replayed candles build them too) ──
    private LocalDate barsSession;
    private List<Leg> barsLegs = List.of();
    private final Map<TssWindow, Double> windowOpens = new HashMap<>();
    private final Map<Instant, TssSignal.Builder[]> builders = new HashMap<>();

    // ── the trading day (live candles only) ──
    private LocalDate day;
    private double dayPnl;
    private int losses;
    private int trades;
    /** Why this day is over; empty while it is not. */
    private String ended = "";
    /** Legs decided or given up today, by start. */
    private final Set<Instant> decided = new HashSet<>();
    /** An order or a trade is open; survives a restart so that a trade that vanished meanwhile is noticed. */
    private boolean exposed;
    private LocalDate closedDayLogged;

    // ── the open trade (LIVE or shadow) ──
    private boolean tradeOpen;
    private Instant openedAt;
    private String openLeg = "";
    /** LIVE: booked P&L, side and average price when the trade was filled. */
    private double realizedAtEntry;
    private int liveSide;
    private double liveEntry;
    /** LIVE: candle on which the entry was sent, null when none is outstanding. */
    private Instant sentAt;
    private int sentCandles;

    /** What the file held at the start, until the first day has begun. */
    private Map<String, String> saved;

    /**
     * @param accountKey "A" for the single-account engine; names the state file {@code tss.<key>.state}
     * @param stateDir   {@code ~/topstep-trading}
     */
    public TssTrader(Engine engine, TssConfig config, String accountKey, Path stateDir) {
        this(engine, config, accountKey, stateDir, TssEntryGate.ALLOW, TssPhaseState.fromConfig());
    }

    public TssTrader(Engine engine, TssConfig config, String accountKey, Path stateDir, TssEntryGate gate, TssPhaseTracker phase) {
        this.engine = engine;
        this.config = config;
        this.scheduler = new TssScheduler(config);
        this.gate = gate;
        this.phase = phase;
        this.accountKey = accountKey;
        this.file = new DayStateFile(stateDir.resolve(STATE_PREFIX + accountKey + ".state"));
        this.tradesCsv = stateDir.resolve(STATE_PREFIX + accountKey + ".trades.csv");
        this.shadow = config.shadow() ? new TssShadowBook(config) : null;
        this.saved = load();
        log("account " + accountKey + ": " + config.summary() + "; " + phase.status() + "; state in " + file.path());
    }

    public TssConfig config() { return config; }

    public TssPhaseTracker phase() { return phase; }

    /** Shadow trades booked since the start, for the trade journal. */
    public synchronized List<Trade> shadowTrades() { return List.copyOf(journal); }

    // ── state file ──────────────────────────────────────────────────────

    private Map<String, String> load() {
        Map<String, String> m = file.load();
        if (m.isEmpty()) return m;
        try {
            String mode = m.getOrDefault("mode", "");
            if (!mode.equals(config.mode().name())) {
                log("tss.mode changed from " + mode + " to " + config.mode() + ": the saved day and phase are dropped (they were " + mode + " results)");
                return Map.of();
            }
            // Checked now, so that a damaged file is noticed at boot and not at 20:00; the phase is restored only from a sound file.
            if (!m.getOrDefault("day", "").isEmpty()) {
                LocalDate.parse(m.get("day"));
                DayStateFile.number(m, "dayPnl");
                DayStateFile.number(m, "losses");
                DayStateFile.number(m, "trades");
                DayStateFile.flag(m, "exposed");
            }
            Map<String, String> p = new TreeMap<>();
            m.forEach((k, v) -> { if (k.startsWith(PHASE_PREFIX)) p.put(k.substring(PHASE_PREFIX.length()), v); });
            phase.restore(p);
            return m;
        } catch (RuntimeException e) {
            file.discard(e.getMessage());
            return Map.of();
        }
    }

    /** After every live candle, and once more when the engine stops. */
    public synchronized void saveDay() {
        if (day == null) return;
        phase.exposed(exposed);
        Map<String, String> m = new TreeMap<>();
        m.put("version", "1");
        m.put("mode", config.mode().name());
        m.put("account", accountKey);
        m.put("day", day.toString());
        m.put("dayPnl", String.valueOf(dayPnl));
        m.put("losses", String.valueOf(losses));
        m.put("trades", String.valueOf(trades));
        m.put("ended", ended);
        m.put("exposed", String.valueOf(exposed));
        m.put("openLeg", openLeg);
        phase.snapshot().forEach((k, v) -> m.put(PHASE_PREFIX + k, v));
        file.save(m);
    }

    // ── candles ─────────────────────────────────────────────────────────

    /** Every MNQ candle, replayed or live. Only a live one can lead to a trade. */
    public synchronized void onCandle(Candle c) {
        if (!SYMBOL.equals(c.getSymbol()) || c.isPartial()) return;
        lastArrival = engine.now();
        Instant t = c.getTimestamp();
        LocalDate session = TssScheduler.sessionOf(t);
        feedBars(c, session);
        if (!engine.isLive(t)) return;
        startDayIfNew(session, t);
        bookWhatClosed(c);
        enforceLimits(c);
        decide(c);
        trackEntry(c);
        saveDay();
    }

    /** The 5-minute candles of every leg the candle falls in, and the open of each window. */
    private void feedBars(Candle c, LocalDate session) {
        if (!session.equals(barsSession)) {
            barsSession = session;
            barsLegs = scheduler.legs(session);
            windowOpens.clear();
            builders.clear();
        }
        Instant t = c.getTimestamp();
        for (Leg leg : barsLegs) {
            if (leg.index() == 0 && t.equals(leg.startInstant())) windowOpens.put(leg.window(), c.getOpen());
            int n = leg.candleIndex(t);
            if (n < 0 || n >= config.direction().candles) continue;
            TssSignal.Builder[] b = builders.computeIfAbsent(leg.startInstant(), k -> new TssSignal.Builder[config.direction().candles]);
            if (b[n] == null) b[n] = new TssSignal.Builder(leg.candleOpen(n));
            b[n].add(c);
        }
    }

    private void startDayIfNew(LocalDate session, Instant t) {
        if (session.equals(day)) return;
        if (day != null) log(String.format(Locale.ROOT, "new trading day %s; %s booked %s in %d trade(s)", session, day, usd(dayPnl), trades));
        day = session;
        dayPnl = 0;
        losses = 0;
        trades = 0;
        ended = "";
        exposed = false;
        openLeg = "";
        decided.clear();
        boolean restored = restoreDay();
        String closed = TssScheduler.closed(session);
        if (closed != null) {
            if (!session.equals(closedDayLogged)) log("no trades on " + session + ": " + closed);
            closedDayLogged = session;
        } else if (!restored) {
            log(session + ": " + barsLegs.size() + " legs, " + barsLegs.stream().map(Leg::label).reduce((a, b) -> a + ", " + b).orElse("none")
                    + " ET; " + phase.status());
        }
        adoptOrMourn(t);
        saveDay();
    }

    /** @return true when the file knows {@link #day}: the engine was restarted during it */
    private boolean restoreDay() {
        Map<String, String> m = saved;
        saved = Map.of();
        if (m.isEmpty() || !m.getOrDefault("day", "").equals(day.toString())) return false;
        dayPnl = DayStateFile.number(m, "dayPnl");
        losses = (int) DayStateFile.number(m, "losses");
        trades = (int) DayStateFile.number(m, "trades");
        ended = m.getOrDefault("ended", "");
        exposed = DayStateFile.flag(m, "exposed");
        openLeg = m.getOrDefault("openLeg", "");
        log(String.format(Locale.ROOT, "restarted during %s: %s booked in %d trade(s), %d loss(es), %s", day, usd(dayPnl), trades, losses,
                ended.isEmpty() ? "the day goes on" : "the day HAS ENDED: " + ended));
        return true;
    }

    /** First live candle of the day: a LIVE position the engine holds becomes ours; a trade that vanished meanwhile ends the day. */
    private void adoptOrMourn(Instant t) {
        boolean open = shadow == null && engine.position() != 0;
        if (open && !tradeOpen) {
            filled(t);
            if (openLeg.isEmpty()) openLeg = "adopted at " + newYork(t);
            log("the engine holds " + engine.position() + " " + SYMBOL + " at " + engine.entryPrice() + ": TSS takes it over (" + openLeg + ")");
        }
        if (exposed && !open) {
            String what = (shadow == null ? "a trade" : "a shadow trade") + " that was open when the engine stopped is gone now and its result is unknown";
            log("WARNING: " + what + ". It is not in the phase profit; compare with TopstepX.");
            if (ended.isEmpty()) endDay("UNKNOWN RESULT: " + what, t);
        }
        exposed = open;
    }

    // ── booking ─────────────────────────────────────────────────────────

    /** SHADOW: simulate the candle. LIVE: notice that the engine went flat. */
    private void bookWhatClosed(Candle c) {
        if (shadow != null) {
            boolean filling = shadow.pending() != null;
            Result r = shadow.onCandle(c);
            if (filling) {   // filled at this candle's open
                tradeOpen = true;
                trades++;
                exposed = true;
                openedAt = c.getTimestamp();
                TssShadowBook.Position p = shadow.open();
                openLeg = p != null ? p.leg() : r.leg();
                log(p != null
                        ? String.format(Locale.ROOT, "SHADOW %s filled %s %d %s at %.2f, stop %.2f, target %.2f", openLeg, name(p.side()),
                                config.contracts(), SYMBOL, p.entry(), p.stop(), p.target())
                        : String.format(Locale.ROOT, "SHADOW %s filled %s %d %s at %.2f and stopped in the same minute", openLeg, name(r.side()),
                                config.contracts(), SYMBOL, r.entry()));
            }
            if (r != null) book(r.side(), r.entry(), r.exit(), r.openedAt(), c.getTimestamp(), r.how().name(), r.pnl(), r.leg());
            return;
        }
        if (tradeOpen && engine.position() == 0 && !engine.entryResting()) {
            double pnl = engine.realizedPnl() - realizedAtEntry;
            double exit = liveEntry + pnl / (liveSide * config.contracts() * TssConfig.POINT_VALUE);   // implied average exit
            book(liveSide, liveEntry, exit, openedAt, c.getTimestamp(), pnl < 0 ? "LOSS" : "WIN", pnl, openLeg);
        }
    }

    /** LIVE: the engine holds the trade now. */
    private void filled(Instant t) {
        tradeOpen = true;
        exposed = true;
        openedAt = t;
        realizedAtEntry = engine.realizedPnl();
        liveSide = Integer.signum(engine.position());
        liveEntry = engine.entryPrice();
    }

    private void book(int side, double entry, double exit, Instant from, Instant to, String how, double pnl, String leg) {
        tradeOpen = false;
        exposed = false;
        dayPnl += pnl;
        if (pnl < 0) losses++;
        phase.booked(pnl, day);
        String tag = shadow == null ? "LIVE" : "SHADOW";
        log(String.format(Locale.ROOT, "%s %s %s %s: %s, day %s after %d trade(s), %d loss(es); %s", tag, leg, how,
                Double.isNaN(entry) ? "" : String.format(Locale.ROOT, "%.2f -> %.2f", entry, exit), usd(pnl), usd(dayPnl), trades, losses, phase.status()));
        telemetry(to, tag + "_EXIT", leg + " " + how + " " + usd(pnl) + ", day " + usd(dayPnl), pnl, dayPnl);
        appendCsv(tag, leg, side, from, entry, to, exit, how, pnl);
        if (shadow != null && side != 0) {
            journal.add(Trade.builder().tradeId("TSS-SHADOW-" + accountKey + "-" + from.getEpochSecond()).symbol(SYMBOL)
                    .side(side > 0 ? OrderSide.BUY : OrderSide.SELL).quantity(config.contracts()).entryPrice(entry).exitPrice(exit)
                    .entryTime(from).exitTime(to.plusSeconds(60)).realizedPnL(pnl).riskAmount(config.riskDollars())
                    .notes("TSS SHADOW " + leg + ": " + how + " (simulated, no order was sent)")
                    .confluenceFactors(List.of("TSS", "SHADOW", leg.split(" ")[0])).tier(TradeTier.TIER_2).build());
        }
        openLeg = "";
        if (phase.blocked() != null) {
            log("!".repeat(60));
            log(phase.blocked());
            log("!".repeat(60));
        }
        if (ended.isEmpty() && config.stopAfterLosses() > 0 && losses >= config.stopAfterLosses()) {
            endDay(String.format(Locale.ROOT, "STOP AFTER LOSSES: %d losing trade(s) today, limit %d", losses, config.stopAfterLosses()), to);
        }
    }

    private void appendCsv(String tag, String leg, int side, Instant from, double entry, Instant to, double exit, String how, double pnl) {
        String line = String.join(",", tag, accountKey, day.toString(), "\"" + leg + "\"", name(side), String.valueOf(config.contracts()),
                String.valueOf(from), Double.isNaN(entry) ? "" : String.format(Locale.ROOT, "%.2f", entry), String.valueOf(to.plusSeconds(60)),
                Double.isNaN(exit) ? "" : String.format(Locale.ROOT, "%.2f", exit), how, String.format(Locale.ROOT, "%.2f", pnl),
                String.format(Locale.ROOT, "%.2f", dayPnl));
        try {
            Files.createDirectories(tradesCsv.toAbsolutePath().getParent());
            boolean fresh = !Files.exists(tradesCsv);
            Files.writeString(tradesCsv, (fresh ? CSV_HEADER + System.lineSeparator() : "") + line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            EngineTelemetry.error("TssTrader.appendCsv", e);
            System.err.println("[TSS] ERROR cannot write " + tradesCsv + ": " + e.getMessage());
        }
    }

    // ── limits ──────────────────────────────────────────────────────────

    /** Day cap, loss cap, the 16:10 flat and the maximum hold. Runs before the decision of the same candle. */
    private void enforceLimits(Candle c) {
        Instant close = c.getTimestamp().plusSeconds(60);
        if (dayEnded()) {
            closeOpen(c, ended.isEmpty() ? phase.blocked() : ended);
            return;
        }
        double best = openBest(c), worst = openWorst(c);
        if (config.maxDailyProfit() > 0 && dayPnl + best >= config.maxDailyProfit()) {
            endDay(String.format(Locale.ROOT, "DAILY PROFIT STOP: the day was up %s, limit $%,.2f", usd(dayPnl + best), config.maxDailyProfit()), close);
            closeOpen(c, ended);
        } else if (config.maxDailyLoss() > 0 && dayPnl + worst <= -config.maxDailyLoss()) {
            endDay(String.format(Locale.ROOT, "DAILY LOSS STOP: the day was at %s, limit -$%,.2f", usd(dayPnl + worst), config.maxDailyLoss()), close);
            closeOpen(c, ended);
        } else if (hasOpen() && between(close, TssConfig.FLAT_BY, SESSION_OPEN)) {
            closeOpen(c, "flat by " + TssConfig.FLAT_BY + " ET");
        } else if (hasOpen() && config.maxHoldMinutes() > 0 && openedAt != null
                && Duration.between(openedAt, close).toMinutes() >= config.maxHoldMinutes()) {
            closeOpen(c, "held " + config.maxHoldMinutes() + " minutes (tss.maxHoldMinutes)");
        }
    }

    private boolean dayEnded() { return !ended.isEmpty() || phase.blocked() != null; }

    private boolean hasOpen() { return shadow != null ? shadow.open() != null : tradeOpen || engine.position() != 0; }

    private double openBest(Candle c) {
        if (shadow != null) return shadow.openBest(c);
        int held = engine.position();
        return held == 0 ? 0 : held * ((held > 0 ? c.getHigh() : c.getLow()) - engine.entryPrice()) * TssConfig.POINT_VALUE;
    }

    private double openWorst(Candle c) {
        if (shadow != null) return shadow.openWorst(c);
        int held = engine.position();
        return held == 0 ? 0 : held * ((held > 0 ? c.getLow() : c.getHigh()) - engine.entryPrice()) * TssConfig.POINT_VALUE;
    }

    /** Close what is open at the market, cancel what rests. Repeated with every candle while something stays. */
    private void closeOpen(Candle c, String why) {
        if (shadow != null) {
            if (shadow.pending() != null) {
                shadow.cancelPending();
                exposed = false;
                log("SHADOW entry withdrawn before its fill: " + why);
            }
            Result r = shadow.closeNow(c);
            if (r != null) {
                log("SHADOW close: " + why);
                book(r.side(), r.entry(), r.exit(), r.openedAt(), c.getTimestamp(), r.how().name(), r.pnl(), r.leg());
            }
            return;
        }
        if (engine.entryResting()) {
            engine.cancelEntry(why, c.getTimestamp());
            sentAt = null;
            exposed = false;
        }
        if (engine.position() != 0) engine.close("TSS " + why);
    }

    private void endDay(String why, Instant at) {
        ended = why;
        saveDay();   // before any close: a crash now must not re-open the day
        log(why + ": no more trades until 17:00 Chicago time");
        telemetry(at, "DAY_ENDED", why, dayPnl, config.maxDailyProfit());
        phase.dayEnded(why, day);
    }

    // ── the decision ────────────────────────────────────────────────────

    private void decide(Candle c) {
        Instant t = c.getTimestamp();
        int need = config.direction().candles;
        for (Leg leg : barsLegs) {
            int n = leg.candleIndex(t);
            if (n < 0 || decided.contains(leg.startInstant())) continue;
            TssSignal.Builder[] b = builders.get(leg.startInstant());
            TssSignal.Builder last = b == null ? null : b[need - 1];
            boolean ready = last != null && (last.complete() || (n >= need && last.usable()));
            if (!ready) {
                // Past the signal candles with nothing usable: the leg is over.
                if (n >= need) skip(leg, t, "NO_DATA", "its first " + need * TssConfig.CANDLE_MINUTES + " minutes were not seen");
                continue;
            }
            decided.add(leg.startInstant());
            List<TssSignal.Bar> bars = new ArrayList<>();
            for (int i = 0; i < need; i++) {
                if (b[i] == null || !b[i].usable()) break;
                bars.add(b[i].bar());
            }
            if (bars.size() < need) {
                skip(leg, t, "NO_DATA", "the open of its " + (bars.size() + 1) + ". 5-minute candle was not seen");
                continue;
            }
            double windowOpen = windowOpens.getOrDefault(leg.window(), Double.NaN);
            if (config.direction() == TssDirection.WINDOW_TREND && Double.isNaN(windowOpen)) {
                skip(leg, t, "NO_DATA", "the window's open at " + leg.window().start + " was not seen (started late?)");
                continue;
            }
            int side = TssSignal.decide(config.direction(), windowOpen, bars);
            String seen = config.direction() == TssDirection.WINDOW_TREND
                    ? String.format(Locale.ROOT, "close %.2f vs window open %.2f", bars.get(0).c(), windowOpen)
                    : String.format(Locale.ROOT, "candles %s / %s", sign(bars.get(0).sign()), sign(bars.get(1).sign()));
            if (!last.complete()) seen += " (the " + HHMM.format(ZonedDateTime.ofInstant(last.open().plusSeconds(240), TssConfig.NEW_YORK)) + " minute is missing)";
            Instant decisionAt = t.plusSeconds(60);
            if (between(decisionAt, TssConfig.LAST_DECISION, SESSION_OPEN)) {
                skip(leg, t, "TIME", seen + ": decided at " + newYork(decisionAt) + ", too close to the " + TssConfig.FLAT_BY + " flat");
            } else if (side == 0) {
                log(leg.label() + " " + seen + " -> no direction, no trade");
                telemetry(t, "TSS_FLAT", leg.label() + ": " + seen, bars.get(0).c(), windowOpen);
            } else if (dayEnded()) {
                skip(leg, t, "DAY_ENDED", seen + " -> want " + name(side) + ", but " + (ended.isEmpty() ? phase.blocked() : ended));
            } else if (inTheWay() != null) {
                skip(leg, t, "POSITION", seen + " -> want " + name(side) + ", but " + inTheWay());
            } else if (!gate.allow(accountKey, SYMBOL, side > 0 ? OrderSide.BUY : OrderSide.SELL)) {
                skip(leg, t, "GATE", seen + " -> want " + name(side) + ", refused by the entry gate (hedge interlock)");
            } else {
                enter(leg, c, side, seen);
            }
        }
    }

    /** What keeps a new entry out, or null. */
    private String inTheWay() {
        if (shadow != null) return shadow.busy() ? "a shadow trade is open" : null;
        if (tradeOpen || engine.position() != 0) return "a position is open";
        if (sentAt != null || engine.entryResting()) return "an entry order rests";
        return engine.busy();
    }

    private void skip(Leg leg, Instant t, String gateName, String why) {
        decided.add(leg.startInstant());
        log(leg.label() + " SKIPPED (" + gateName + "): " + why);
        telemetry(t, "TSS_SKIP_" + gateName, leg.label() + ": " + why, Double.NaN, Double.NaN);
    }

    private void enter(Leg leg, Candle c, int side, String seen) {
        Instant t = c.getTimestamp();
        String what = String.format(Locale.ROOT, "%s %s -> %s %d %s at the market, target %.2f points ($%,.0f), stop %.2f points ($%,.0f)",
                leg.label(), seen, name(side), config.contracts(), SYMBOL, config.targetDistance(), config.rewardDollars(),
                config.stopDistance(), config.riskDollars());
        if (shadow != null) {
            shadow.enter(side, t.plusSeconds(60), leg.label());
            exposed = true;
            log("SHADOW " + what + " (no order is sent)");
            telemetry(t, "SHADOW_ENTRY", what, side, c.getClose());
            return;
        }
        double limit = round(c.getClose() + side * THROUGH_MARKET_TICKS * TssConfig.TICK);
        double stop = round(limit - side * config.stopDistance());
        double target = round(limit + side * config.targetDistance());
        String reason = String.format(Locale.ROOT, "TSS %s %d %s limit %.2f stop %.2f target %.2f (%s)", name(side), config.contracts(), SYMBOL,
                limit, stop, target, leg.label());
        log("LIVE " + what);
        telemetry(t, "TSS_ENTRY", reason, limit, stop);
        exposed = true;
        openLeg = leg.label();
        sentAt = t;
        sentCandles = 0;
        engine.enter(new StrategySignalEvent(side > 0 ? SignalType.LONG_ENTRY : SignalType.SHORT_ENTRY, SYMBOL,
                side > 0 ? OrderSide.BUY : OrderSide.SELL, limit, stop, target, reason, TradeTier.TIER_2, config.contracts(),
                config.targetDistance() / config.stopDistance(), new double[0][], false, t).from(LiveStrategy.TSS));
    }

    /** LIVE, from the candle after the entry was sent: its fill, or its cancellation when it does not fill. */
    private void trackEntry(Candle c) {
        if (shadow != null || sentAt == null || sentAt.equals(c.getTimestamp())) return;
        if (engine.position() != 0) {
            filled(c.getTimestamp());
            trades++;
            sentAt = null;
            log(String.format(Locale.ROOT, "LIVE %s filled: %d %s at %.2f", openLeg, engine.position(), SYMBOL, engine.entryPrice()));
        } else if (engine.entryResting()) {
            if (++sentCandles >= CANCEL_AFTER_CANDLES) {
                engine.cancelEntry("TSS: not filled after " + CANCEL_AFTER_CANDLES + " candles", c.getTimestamp());
                sentAt = null;
                exposed = false;
                openLeg = "";
            }
        } else {
            log("LIVE " + openLeg + ": the entry did not fill (refused or cancelled), the leg is over");
            sentAt = null;
            exposed = false;
            openLeg = "";
        }
    }

    // ── clock ───────────────────────────────────────────────────────────

    /**
     * Every 30 s from the engine's scheduler: closes a LIVE trade that nobody watches (no candle for {@link #FEED_TIMEOUT})
     * and one still open at 16:10 when the candles stopped. Shadow trades need candles and wait for them.
     */
    public void tick() {
        Instant now = engine.now();
        Instant last = lastArrival;
        if (last == null) {
            lastArrival = now;
            return;
        }
        if (shadow != null || engine.position() == 0) return;
        boolean late = between(now, TssConfig.FLAT_BY, LocalTime.of(17, 0));
        boolean dead = Duration.between(last, now).compareTo(FEED_TIMEOUT) >= 0;
        if (!late && !dead) return;
        lastArrival = now;
        log(dead ? "no " + SYMBOL + " candle since " + newYork(last) + " ET: closing the position" : "past " + TssConfig.FLAT_BY + " ET: closing the position");
        engine.close(dead ? "TSS: no " + SYMBOL + " candle for " + FEED_TIMEOUT.toMinutes() + " minutes" : "TSS flat by " + TssConfig.FLAT_BY + " ET");
    }

    /** The engine stops: the day is saved once more. */
    public synchronized void onStop() { saveDay(); }

    /** For the boot summary. */
    public String status() { return config.summary(); }

    // ── helpers ─────────────────────────────────────────────────────────

    private void telemetry(Instant at, String gateName, String reason, double a, double b) {
        engine.telemetry(new GateDecisionEvent(SYMBOL, at, EngineTelemetry.sessionOf(at), "TSS", gateName,
                "TSS " + accountKey + " " + config.mode() + ": " + reason, a, b));
    }

    /** New York wall-clock time of {@code t} in [from, to). The trading day starts at 18:00, so 20:00 is never "after 16:10". */
    private static boolean between(Instant t, LocalTime from, LocalTime to) {
        LocalTime lt = t.atZone(TssConfig.NEW_YORK).toLocalTime();
        return !lt.isBefore(from) && lt.isBefore(to);
    }

    private static String newYork(Instant t) { return HHMM.format(t.atZone(TssConfig.NEW_YORK)); }

    private static String name(int side) { return side > 0 ? "LONG" : side < 0 ? "SHORT" : "FLAT"; }

    private static String sign(int s) { return s > 0 ? "up" : s < 0 ? "down" : "doji"; }

    private static double round(double price) { return Math.round(price / TssConfig.TICK) * TssConfig.TICK; }

    static String usd(double v) { return TssPhaseState.usd(v); }

    private static void log(String s) { System.out.println("[TSS] " + s); }
}
