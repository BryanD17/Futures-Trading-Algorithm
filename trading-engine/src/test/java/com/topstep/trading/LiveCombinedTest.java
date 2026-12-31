package com.topstep.trading;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.SetupCancelledEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.execution.BracketOrderManager;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * live.strategy=COMBINED on the real LiveEngineRunner and a fake broker, and the saved day of live.strategy=MOMENTUM.
 * Made-up prices, as in {@link LiveMomentumTest}: 30100 is above today's noise area, 30030 inside, 29900 below. A momentum
 * long opens 5 contracts at 30102, so one point is $10 and its stop at 30047 costs $550.
 */
class LiveCombinedTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final double INSIDE = 30030, ABOVE = 30100;

    private LocalDate today = LocalDate.of(2026, 10, 14);
    @TempDir Path dir;
    private final Broker broker = new Broker();
    private final MovingClock clock = new MovingClock();
    private final List<GateDecisionEvent> gates = new CopyOnWriteArrayList<>();
    private final List<PositionClosedEvent> closed = new CopyOnWriteArrayList<>();
    private final Map<String, String> saved = new LinkedHashMap<>();
    private final PrintStream console = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private LiveEngineRunner runner;
    /** Minutes since 09:30 of the next candle. */
    private int minute;

    private static final class MovingClock extends Clock {
        volatile Instant now;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class Broker extends LadderHarness.FakeBroker {
        final Map<String, MarketDataListener> listeners = new ConcurrentHashMap<>();
        List<Candle> replay = List.of();
        List<Candle> history;
        @Override public void subscribeMarketData(String s, MarketDataListener l) {
            listeners.put(s, l);
            if (s.equals("MNQ")) replay.forEach(l::onCandle);
        }
        volatile long viewTakesMs;
        @Override public BrokerSnapshot fetchBrokerSnapshot() {
            BrokerSnapshot s = super.fetchBrokerSnapshot();
            sleep(viewTakesMs);
            return s;
        }
        @Override public List<Candle> fetchThirtyMinuteBars(String symbol, int days) { return history; }
        /** What the broker has for the account; null = it cannot tell. */
        volatile com.topstep.trading.connector.AccountBooks books;
        @Override public com.topstep.trading.connector.AccountBooks fetchAccountBooks(Instant since) { return books; }
    }

    private List<Candle> days(int n) {
        List<Candle> out = new ArrayList<>();
        for (LocalDate d = today.minusDays(1); n > 0; d = d.minusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            n--;
            for (int s = 0; s < 13; s++) {
                out.add(new Candle("MNQ", d.atTime(LocalTime.of(9, 30).plusMinutes(30L * s)).atZone(NY).toInstant(),
                        s == 0 ? 30000 : 30030, 30030, 30000, 30030, 1000));
            }
        }
        return out;
    }

    private Instant at(int minute) { return today.atTime(9, 30).plusMinutes(minute).atZone(NY).toInstant(); }

    private Candle candle(String symbol, int minute, double price) {
        return new Candle(symbol, at(minute), price, price, price, price, 10);
    }

    @BeforeEach void quiet() {
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        broker.history = days(14);
        set("live.strategy", "COMBINED");
        set("ote.stats.file", dir.resolve("ote").toString());
        set("profile.sim.file", dir.resolve("profiles").toString());
    }

    @AfterEach void stop() {
        try {
            EngineFacade.getInstance().stop();
        } finally {
            System.setOut(console);
            saved.forEach((k, v) -> { if (v == null) System.clearProperty(k); else System.setProperty(k, v); });
            EngineConfig.reset();
            com.topstep.trading.event.EngineTelemetry.resetForTests();
        }
    }

    private void set(String key, String value) {
        if (!saved.containsKey(key)) saved.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private LiveEngineRunner newRunner() {
        EngineConfig.reset();
        return new LiveEngineRunner(50_000, ScalpConfig.activeRiskLimits(), broker, clock, dir.resolve("orders.txt"));
    }

    /** Start at 09:30 + {@code from} minutes; the minutes before are replayed at one price per half hour. */
    private void start(int from, double... replay) throws Exception {
        List<Candle> earlier = new ArrayList<>();
        for (int i = 0; i < from; i++) earlier.add(candle("MNQ", i, replay[Math.min(i / 30, replay.length - 1)]));
        broker.replay = earlier;
        broker.price = earlier.get(from - 1).getClose();
        minute = from;
        clock.now = at(from).plusSeconds(5);
        runner = newRunner();
        runner.getEventBusForTest().subscribe(GateDecisionEvent.class, gates::add);
        runner.getEventBusForTest().subscribe(PositionClosedEvent.class, closed::add);
        Thread t = new Thread(runner::start, "live-combined");
        t.setDaemon(true);
        t.start();
        for (long end = System.nanoTime() + 40_000_000_000L; !runner.isRunning(); Thread.sleep(5)) {
            assertThat(runner.getStartFailure()).isNull();
            assertThat(System.nanoTime()).as("engine starts").isLessThan(end);
        }
        clock.now = at(from).plusSeconds(61);
        for (String s : List.of("MES", "MGC")) broker.listeners.get(s).onCandle(candle(s, from, 5000));
    }

    /** Stop the engine as the owner does and start it again a minute later; the broker keeps what it has. */
    private void restart(double... replay) throws Exception {
        EngineFacade.getInstance().stop();
        broker.deliver(null);
        log.reset();
        start(minute, replay);
    }

    private void start() throws Exception { start(20, INSIDE); }

    private void live(int to, double price) {
        while (minute < to) one(price);
    }

    private void one(double price) { one(price, price, price); }

    private void one(double high, double low, double close) {
        clock.now = at(minute).plusSeconds(61);
        broker.price = close;
        broker.listeners.get("MNQ").onCandle(new Candle("MNQ", at(minute++), close, high, low, close, 10));
        settle();
    }

    /** Everything is reported, and then every contract has its stop. */
    private void settle() {
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        broker.deliver(null);
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        assertThat(broker.stops(OrderSide.SELL)).as("%s", broker.ops).isEqualTo(Math.max(0, broker.position));
        assertThat(broker.stops(OrderSide.BUY)).as("%s", broker.ops).isEqualTo(Math.max(0, -broker.position));
    }

    private void trade(double price) {
        broker.trade(price);
        settle();
    }

    /** Long 5 at 30102 by the 10:30 decision. */
    private void openMomentum() throws Exception {
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        trade(ABOVE);
        assertThat(broker.position).as("%s", broker.ops).isEqualTo(5);
    }

    private StrategySignalEvent v7(double entry, double stop, double target) {
        boolean isLong = stop < entry;
        return new StrategySignalEvent(isLong ? StrategySignalEvent.SignalType.LONG_ENTRY : StrategySignalEvent.SignalType.SHORT_ENTRY,
                "MNQ", isLong ? OrderSide.BUY : OrderSide.SELL, entry, stop, target, "v7", TradeTier.TIER_4, 1, 4.0, null, false, at(minute - 1));
    }

    private void send(StrategySignalEvent s) {
        runner.getEventBusForTest().publish(s);
        settle();
    }

    /** What the scheduler does every 5 seconds. */
    private void monitor() throws Exception {
        var m = LiveEngineRunner.class.getDeclaredMethod("monitorRisk");
        m.setAccessible(true);
        m.invoke(runner);
        settle();
    }

    private int enginePosition() {
        var p = runner.getAccountState().getPosition("MNQ");
        return p == null ? 0 : p.getQuantity();
    }

    private double booked() { return runner.getAccountState().getRealizedPnL(); }
    private String text() { return log.toString(StandardCharsets.UTF_8); }
    private List<String> placed() { return broker.ops.stream().filter(o -> o.startsWith("PLACE")).map(o -> o.replaceFirst("PLACE \\d+ ", "")).toList(); }
    private List<String> entries() { return placed().stream().filter(o -> o.matches("(BUY|SELL) LIMIT .*") && near(o)).toList(); }
    private static boolean near(String o) { return Math.abs(Double.parseDouble(o.substring(o.indexOf('@') + 1)) - INSIDE) < 400; }
    private List<String> markets() { return broker.ops.stream().filter(o -> o.startsWith("MARKET")).toList(); }
    private boolean flat() { return broker.position == 0 && broker.book.isEmpty() && enginePosition() == 0; }

    private void state(String phase, double phaseProfit, String day, double dayPnl, String owner, boolean exposed) throws Exception {
        Files.writeString(dir.resolve("combined.state"), "phase=" + phase + "\nphaseProfit=" + phaseProfit + "\nfinished=false\nday=" + day
                + "\ndayPnl=" + dayPnl + "\nended=\nowner=" + owner + "\nexposed=" + exposed + "\n");
    }

    private String savedState() throws Exception { return Files.readString(dir.resolve("combined.state")); }

    // ── size ────────────────────────────────────────────────────────────

    @Test void momentumTradesFiveContractsWithAStopOf55Points() throws Exception {
        openMomentum();
        assertThat(placed()).containsExactly("BUY LIMIT 5 @ 30102.0", "SELL STOP 5 @ 30047.0", "SELL LIMIT 5 @ 31306.0");
        assertThat(text()).contains("strategy   COMBINED (model 1: momentum and V7, one position at a time), phase EVAL, phase profit +$0.00 of $3000,"
                        + " today +$0.00 with limits +$1550 / -$1000, at most 5 MNQ and $550 risk a trade, state in " + dir.resolve("combined.state")
                        + ", momentum: 14/14 days of history")
                .contains("MOMENTUM LONG 5 MNQ limit 30102.00 stop 30047.00 (55.00 points, $550.00)").doesNotContain("only logs (SHADOW)", "NO TRADES");
        live(120, 30040);
        assertThat(markets()).as("its own exit rule is unchanged").containsExactly("MARKET SELL 5");
        assertThat(booked()).isEqualTo(-620).isEqualTo(broker.cash * 2);
    }

    @Test void v7TradesAsManyContractsAsItsStopAllowsAtItsOwnPrices() throws Exception {
        start();
        one(INSIDE);
        send(v7(30020, 29920, 30220));
        assertThat(placed()).containsExactly("BUY LIMIT 2 @ 30020.0");
        trade(30020);
        assertThat(placed()).containsExactly("BUY LIMIT 2 @ 30020.0", "SELL STOP 2 @ 29920.0", "SELL LIMIT 2 @ 30220.0");
        trade(30220);
        assertThat(flat()).isTrue();
        assertThat(booked()).isEqualTo(800);

        one(INSIDE);
        send(v7(30020, 30005, 30080));
        assertThat(placed()).last().isEqualTo("BUY LIMIT 5 @ 30020.0");
    }

    @Test void v7TakesItsFirstPartAtEquilibriumAsBefore() throws Exception {
        start();
        one(INSIDE);
        send(v7(30020, 29965, 30200).withSnapshot(new SetupSnapshot("MNQ", OrderSide.BUY, at(minute - 1), 30020, 29965, 30100, 30200,
                30010, 30025, 30005, 30030, 1, Map.of())));
        trade(30020);
        assertThat(placed()).containsExactlyInAnyOrder("BUY LIMIT 5 @ 30020.0", "SELL STOP 5 @ 29965.0", "SELL LIMIT 3 @ 30100.0", "SELL LIMIT 2 @ 30200.0");
        trade(30100);
        assertThat(enginePosition()).isEqualTo(2);
        assertThat(savedState()).as("booked at once").contains("dayPnl=480.0", "phaseProfit=480.0");
        assertThat(broker.book.values()).anyMatch(r -> r.type == BracketBroker.ORDER_TYPE_STOP && r.price > 30020);
    }

    @Test void aV7StopTooWideForOneContractIsSkippedAndTheSetupReleased() throws Exception {
        start();
        one(INSIDE);
        send(v7(30020, 29744.75, 30500));
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("SIZE") && g.getReason().contains("275.25 points"));
        assertThat(closed).hasSize(1).allMatch(c -> c.getPnl() == 0);
        send(v7(30020, 29745, 30500));
        assertThat(placed()).containsExactly("BUY LIMIT 1 @ 30020.0");
    }

    @Test void onlyMnqIsTraded() throws Exception {
        start();
        one(INSIDE);
        send(new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MGC", OrderSide.BUY, 5000, 4990, 5030, "gold",
                TradeTier.TIER_4, 1, 3.0, null, false, at(minute - 1)));
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("SHADOW") && g.getSymbol().equals("MGC"));
    }

    // ── one position at a time ──────────────────────────────────────────

    @Test void aRestingV7OrderKeepsMomentumOutAndTheDecisionIsNotMadeUpFor() throws Exception {
        start();
        live(55, INSIDE);
        send(v7(30020, 29965, 30200));
        live(60, ABOVE);
        assertThat(text()).contains("have FLAT, want LONG -> SKIPPED: V7 was first, an entry order rests");
        assertThat(entries()).containsExactly("BUY LIMIT 5 @ 30020.0");
        live(62, ABOVE);
        assertThat(broker.limits(OrderSide.BUY)).as("momentum's 3-candle rule does not touch it").isEqualTo(5);
        send(v7(30025, 29970, 30200));
        assertThat(entries()).as("nor does a second V7 setup").hasSize(1);
        runner.getEventBusForTest().publish(new SetupCancelledEvent("MNQ", "invalidated", at(61)));
        settle();
        assertThat(broker.book).as("the end of the V7 setup cancels its own order").isEmpty();
        one(ABOVE);
        monitor();
        live(89, ABOVE);
        assertThat(entries()).as("not queued").hasSize(1);
        live(90, ABOVE);
        assertThat(entries()).as("the next decision counts again").hasSize(2);
    }

    @Test void momentumNeitherClosesNorReversesAV7Trade() throws Exception {
        start();
        live(50, INSIDE);
        send(v7(30020, 29965, 30320));
        trade(30020);
        live(60, 29980);                      // momentum wants short
        live(90, INSIDE);                     // momentum wants nothing
        assertThat(markets()).isEmpty();
        live(361, INSIDE);                    // its 15:30 exit is not V7's
        assertThat(markets()).isEmpty();
        assertThat(enginePosition()).isEqualTo(5);
        trade(30320);
        assertThat(flat()).as("%s", broker.ops).isTrue();
        assertThat(booked()).isEqualTo(3000);
    }

    @Test void anOpenMomentumTradeKeepsV7Out() throws Exception {
        openMomentum();
        send(v7(30090, 30040, 30200));
        assertThat(entries()).hasSize(1);
        assertThat(gates).anyMatch(g -> g.getGate().equals("POSITION") && g.getReason().contains("a trade is open (MNQ 5)"));
        assertThat(closed).as("the V7 setup is released").hasSize(1);
        runner.getEventBusForTest().publish(new SetupCancelledEvent("MNQ", "invalidated", at(minute - 1)));
        settle();
        assertThat(enginePosition()).isEqualTo(5);
    }

    @Test void aRestingMomentumOrderKeepsV7OutAndSurvivesTheEndOfAV7Setup() throws Exception {
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        send(v7(30090, 30040, 30200));
        assertThat(entries()).containsExactly("BUY LIMIT 5 @ 30102.0");
        runner.getEventBusForTest().publish(new SetupCancelledEvent("MNQ", "invalidated", at(minute - 1)));
        settle();
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(5);
    }

    @Test void ofTwoSignalsAtTheSameMomentOnlyOneIsTraded() throws Exception {
        start();
        one(INSIDE);
        broker.viewTakesMs = 200;
        runner.getEventBusForTest().publish(v7(30020, 29965, 30200));
        runner.getEventBusForTest().publish(new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY, 30032, 29977,
                31000, "momentum", TradeTier.TIER_2, 5, 10, null, false, at(minute - 1)).from(LiveStrategy.MOMENTUM));
        settle();
        broker.viewTakesMs = 0;
        assertThat(entries()).as("%s", broker.ops).hasSize(1);
        assertThat(gates).anyMatch(g -> g.getGate().equals("POSITION"));
        // The order in the book belongs to the strategy that is remembered as its owner.
        assertThat(savedState()).contains("owner=" + (entries().get(0).endsWith("30020.0") ? "V7" : "MOMENTUM"));
    }

    @Test void aPositionOnlyTheBrokerKnowsKeepsBothOut() throws Exception {
        start();
        live(30, INSIDE);
        live(59, ABOVE);
        broker.stale = new BracketBroker.BrokerPosition("MES", "C", true, 1, 5000);
        send(v7(30090, 30040, 30200));
        one(ABOVE);
        broker.stale = null;
        broker.snapshotDown = true;
        send(v7(30090, 30040, 30200));
        broker.snapshotDown = false;
        assertThat(entries()).isEmpty();
    }

    // ── daily limits ────────────────────────────────────────────────────

    @Test void theEvalDayEndsAt1550AndGoesOnTheNextTradingDay() throws Exception {
        openMomentum();
        one(30256.75, 30100, 30250);          // $1547.50
        assertThat(markets()).isEmpty();
        one(30257, 30240, 30250);
        assertThat(markets()).containsExactly("MARKET SELL 5");
        assertThat(booked()).as("what the market gave").isEqualTo(1480);
        assertThat(text()).contains("DAILY WIN STOP: the day was at +$1550.00, limit +$1550.00");
        live(150, 30400);
        send(v7(30390, 30360, 30480));
        assertThat(entries()).hasSize(1);
        assertThat(gates).anyMatch(g -> g.getGate().equals("DAY_LIMIT"));
        assertThat(flat()).isTrue();

        minute = 1440;                        // the next day; 3000 - 1480 = 1520 is left
        one(30400);
        send(v7(30390, 30335, 30990));
        trade(30390);
        assertThat(enginePosition()).isEqualTo(5);
        one(30541.75, 30390, 30500);
        assertThat(enginePosition()).isEqualTo(5);
        one(30542, 30500, 30530);
        assertThat(flat()).isTrue();
        assertThat(text()).contains("limit +$1520.00 (what was left to the phase target)");
    }

    @Test void theEvalDayEndsAtMinus1000OverBothStrategiesWithoutTheKillSwitch() throws Exception {
        openMomentum();
        trade(30047);
        assertThat(booked()).isEqualTo(-550);
        one(30047);
        send(v7(30040, 29985, 31000));
        assertThat(entries()).as("still at full size").last().isEqualTo("BUY LIMIT 5 @ 30040.0");
        trade(30040);
        one(30040, 29995.25, 30000);          // -$447.50
        assertThat(markets()).isEmpty();
        one(30000, 29995, 29994);
        assertThat(markets()).containsExactly("MARKET SELL 5");
        assertThat(flat()).as("%s", broker.ops).isTrue();
        assertThat(booked()).isEqualTo(-1010).isEqualTo(broker.cash * 2);
        assertThat(text()).contains("DAILY LOSS STOP: the day was at -$1000.00, limit -$1000.00");
        monitor();
        assertThat(runner.isKillSwitchActive()).as("it would also block tomorrow").isFalse();
        live(200, ABOVE);
        assertThat(entries()).hasSize(2);

        minute = 1440;
        one(ABOVE);
        send(v7(30090, 30035, 30200));
        assertThat(entries()).as("a new trading day").hasSize(3);
    }

    @Test void aShortIsValuedTheOtherWayRound() throws Exception {
        start();
        one(INSIDE);
        send(v7(30040, 30095, 29000));
        trade(30040);
        assertThat(enginePosition()).isEqualTo(-5);
        one(30060, 29886, 29900);
        assertThat(markets()).as("$1540").isEmpty();
        one(29900, 29885, 29890);
        assertThat(markets()).containsExactly("MARKET BUY 5");
    }

    @Test void fundedStopsAtMinus700AndHasNoDailyWinCap() throws Exception {
        set("account.phase", "FUNDED");
        openMomentum();
        assertThat(text()).contains("phase FUNDED", "limits +$3000 / -$700");
        one(30300, 30100, 30110);             // +$1980
        assertThat(markets()).isEmpty();
        trade(30047);
        one(30047);
        send(v7(30040, 29985, 30200));
        trade(30040);
        one(30040, 30025.25, 30030);
        assertThat(markets()).isEmpty();
        one(30040, 30025, 30030);
        assertThat(markets()).containsExactly("MARKET SELL 5");
        assertThat(text()).contains("limit -$700.00");
    }

    @Test void aCloseThatIsRefusedLeavesTheStopAndIsRepeated() throws Exception {
        openMomentum();
        broker.failMarket = 1000;
        one(30257, 30240, 30250);
        live(66, 30250);                      // settle() checks after every candle: working stops == position
        assertThat(broker.position).isEqualTo(5);
        assertThat(broker.ops).noneMatch(o -> o.startsWith("CANCEL"));
        broker.failMarket = 0;
        one(30250);
        assertThat(markets()).containsExactly("MARKET SELL 5");
        assertThat(flat()).as("%s", broker.ops).isTrue();
    }

    @Test void aRefusedCloseOfAV7TradeIsRepeatedToo() throws Exception {
        start();
        one(INSIDE);
        send(v7(30020, 29965, 31000));
        trade(30020);
        broker.failMarket = 1;
        one(30175, 30100, 30150);
        assertThat(broker.position).isEqualTo(5);
        one(30150);
        assertThat(flat()).as("%s", broker.ops).isTrue();
        assertThat(booked()).isEqualTo(1300);
    }

    @Test void theEndOfTheDayCancelsARestingOrder() throws Exception {
        state("EVAL", -950, "2026-10-14", -950, "", false);
        start();
        one(INSIDE);
        send(v7(30020, 29965, 30200));
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(5);
        runner.getAccountState().recordRealizedPnL(-60);   // a late booking
        one(INSIDE);
        assertThat(broker.book).isEmpty();
    }

    // ── phase ───────────────────────────────────────────────────────────

    @Test void reachingThePhaseTargetClosesAndStopsForGood() throws Exception {
        state("EVAL", 2500, "2026-10-13", 700, "V7", false);
        openMomentum();
        assertThat(text()).contains("phase profit +$2500.00 of $3000, today +$0.00 with limits +$500 / -$1000");
        one(30152, 30110, 30152);
        assertThat(markets()).containsExactly("MARKET SELL 5");
        String passed = "EVAL PASSED (+$3,000): stop. Activate the funded account, set account.phase=FUNDED, reset state";
        assertThat(text()).contains(passed);
        minute = 1440;
        one(ABOVE);
        send(v7(30090, 30040, 30200));
        assertThat(entries()).as("not tomorrow either").hasSize(1);

        restart(INSIDE);
        assertThat(text()).contains("NO TRADES NOW: " + passed);
        one(ABOVE);
        send(v7(30090, 30040, 30200));
        assertThat(entries()).hasSize(1);

        set("account.phase", "FUNDED");       // what the owner does next
        restart(INSIDE);
        assertThat(text()).contains("NEW PHASE", "phase FUNDED, phase profit +$0.00");
        one(ABOVE);
        send(v7(30090, 30040, 30200));
        assertThat(entries()).hasSize(2);
    }

    @Test void theFundedTargetIsTheHandoff() throws Exception {
        set("account.phase", "FUNDED");
        openMomentum();
        one(30401.75, 30300, 30400);
        assertThat(markets()).isEmpty();
        one(30402, 30300, 30402);
        assertThat(flat()).isTrue();
        assertThat(text()).contains("HANDOFF: big day done (+$3,000). The owner trades the $250 days himself.");
    }

    @Test void theProfitTargetCountsFromTheStartOfThePhaseNotOfTheEngine() throws Exception {
        state("EVAL", -1500, "2026-10-13", 0, "", false);
        start();
        runner.getAccountState().recordRealizedPnL(1500);
        minute = 1440;
        one(INSIDE);
        runner.getAccountState().recordRealizedPnL(1500);
        one(INSIDE);
        send(v7(30020, 29965, 30200));
        assertThat(entries()).as("phase profit is $1500").hasSize(1);
    }

    // ── restart ─────────────────────────────────────────────────────────

    @Test void anEndedDayStaysEndedAfterARestart() throws Exception {
        openMomentum();
        one(30257, 30240, 30250);
        restart(INSIDE, ABOVE, 30250);
        assertThat(text()).contains("phase profit +$1480.00", "NO TRADES NOW: DAILY WIN STOP");
        live(90, 30300);
        send(v7(30290, 30250, 30400));
        assertThat(entries()).hasSize(1);
    }

    @Test void theRunningDayGoesOnAfterARestart() throws Exception {
        openMomentum();
        trade(30047);
        restart(INSIDE, ABOVE, 30047);
        assertThat(text()).contains("today -$550.00 with limits");
        one(30047);
        send(v7(30040, 29985, 30200));
        trade(30040);
        one(30040, 29995, 30000);
        assertThat(markets()).containsExactly("MARKET SELL 5");
    }

    @Test void stoppingWithAnOpenTradeBooksItBeforeTheConnectionGoes() throws Exception {
        openMomentum();
        one(30150);
        Thread reports = new Thread(() -> {
            for (int i = 0; i < 100 && broker.position != 0; i++) sleep(20);
            sleep(200);
            broker.deliver(null);             // about when the poller would notice
        });
        reports.start();
        EngineFacade.getInstance().stop();
        reports.join();
        assertThat(savedState()).contains("phaseProfit=480.0", "exposed=false");
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Test void aV7TradeAdoptedAfterACrashIsStillV7s() throws Exception {
        state("EVAL", 0, "2026-10-14", 0, "V7", true);
        broker.position = 5;
        broker.average = 30020;
        start(75, INSIDE);
        live(120, INSIDE);
        assertThat(enginePosition()).isEqualTo(5);
        assertThat(markets()).as("momentum would have closed it at 11:00").isEmpty();
        one(30175, INSIDE, 30170);
        assertThat(markets()).as("the shared limit does").containsExactly("MARKET SELL 5");
    }

    @Test void aTradeThatEndedWhileTheEngineWasDownEndsTheDay() throws Exception {
        state("EVAL", 100, "2026-10-14", 100, "MOMENTUM", true);
        start();
        assertThat(text()).contains("NO TRADES NOW: UNKNOWN RESULT", "correct phaseProfit in");
        live(60, ABOVE);
        assertThat(broker.ops).isEmpty();
    }

    @Test void aBrokerViewThatIsMissingAtTheStartIsAskedForAgain() throws Exception {
        state("EVAL", 100, "2026-10-14", 100, "MOMENTUM", true);
        broker.snapshotDown = true;
        start();
        one(ABOVE);
        send(v7(30090, 30040, 30200));
        assertThat(broker.ops).isEmpty();
        broker.snapshotDown = false;
        one(ABOVE);
        assertThat(text()).contains("DAY", "UNKNOWN RESULT");
    }

    @Test void aPositionThatVanishesWithoutAReportEndsTheDay() throws Exception {
        openMomentum();
        broker.position = 0;
        broker.book.clear();
        var f = LiveEngineRunner.class.getDeclaredField("bracketManager");
        f.setAccessible(true);
        ((BracketOrderManager) f.get(runner)).reconcileWithBroker();
        ((BracketOrderManager) f.get(runner)).reconcileWithBroker();
        settle();
        assertThat(enginePosition()).isZero();
        live(90, ABOVE);
        assertThat(entries()).hasSize(1);
        assertThat(text()).contains("UNKNOWN RESULT");
    }

    // ── the rest ────────────────────────────────────────────────────────

    @Test void theNewsPauseStopsV7Too() throws Exception {
        set("advisor.news.mode", "ACTIVE");
        set("news.calendarFile", dir.resolve("news.csv").toString());
        Files.writeString(dir.resolve("news.csv"), "date,time,name,currency,impact,category,forecast,actual,previous,unit\n"
                + "2026-10-14,10:00,Consumer Price Index,USD,HIGH,INFLATION,0.3,,0.2,%\n");
        start();
        live(28, INSIDE);
        send(v7(30020, 29965, 30200));
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("NEWS"));
    }

    @Test void withoutHistoryOnlyV7Trades() throws Exception {
        broker.history = days(3);
        start();
        assertThat(text()).contains("!! NO MOMENTUM TRADES: price history is missing");
        one(INSIDE);
        send(v7(30020, 29965, 30200));
        assertThat(entries()).hasSize(1);
    }

    @Test void settingsThatDoNotFitStopTheStart() {
        clock.now = at(0);
        set("risk.phaseAware", "true");
        assertThatThrownBy(this::newRunner).hasMessageContaining("risk.phaseAware=false");
        set("risk.phaseAware", "false");
        set("combined.eval.maxDailyLoss", "0");
        assertThatThrownBy(this::newRunner).hasMessageContaining("cannot be switched off");
    }

    // ── live.strategy=MOMENTUM: its day survives a restart ──────────────

    private void openAlone() throws Exception {
        set("live.strategy", "MOMENTUM");
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        trade(ABOVE);
        assertThat(broker.position).isEqualTo(1);
    }

    @Test void momentumAloneKeepsAnEndedDayEnded() throws Exception {
        set("momentum.maxDailyProfit", "500");
        openAlone();
        one(30352, 30290, 30320);
        assertThat(flat()).isTrue();
        restart(INSIDE, ABOVE, 30320);
        live(390, 30600);
        assertThat(entries()).hasSize(1);
        assertThat(text()).contains("the day HAS ENDED").doesNotContain("counts from now on");
        assertThat(Files.exists(dir.resolve("combined.state"))).isFalse();
        minute = 1440;
        live(1470, 30600);
        live(1500, 31500);
        assertThat(broker.limits(OrderSide.BUY)).as("tomorrow it trades").isEqualTo(1);
    }

    @Test void momentumAloneKeepsTheProfitAndTheLockOfTheDay() throws Exception {
        set("momentum.maxDailyProfit", "1000");
        set("momentum.profitLock", "true");
        openAlone();
        live(75, 30110);
        one(30460, 30110, 30300);
        live(90, 30330);                      // the lock is set at 1.43 R = 30281
        assertThat(text()).contains("falls to 1.43 R");
        runner.flattenAllPositions("by hand");
        settle();
        assertThat(booked()).isEqualTo(456);
        one(30330);
        restart(INSIDE, ABOVE, 30330, 30330);
        assertThat(text()).doesNotContain("PROFIT LOCK off");
        live(120, 30330);
        trade(30330);                         // in again at 30332
        assertThat(text()).contains("restarted during the day: $456.00 booked today so far, the day goes on");
        one(30603.75, 30320, 30500);          // $543.50 more
        assertThat(markets()).hasSize(1);
        one(30604, 30400, 30500);
        assertThat(markets()).hasSize(2);
        assertThat(text()).contains("DAILY PROFIT STOP: the day was up $1000.00");
    }

    @Test void momentumAloneStartsFreshFromABrokenFile() throws Exception {
        set("momentum.maxDailyProfit", "500");
        Files.writeString(dir.resolve("momentum.state"), "day=2026-10-14\ndone=perhaps\n");
        openAlone();
        assertThat(Files.exists(dir.resolve("momentum.state.bad"))).isTrue();
    }

    private com.topstep.trading.connector.AccountBooks byHand(double net) {
        return new com.topstep.trading.connector.AccountBooks("50KTC-TEST", 50_000 + net,
                List.of(new com.topstep.trading.connector.AccountBooks.Execution("1", "by-hand", at(0), net, 0)), true);
    }

    /** The owner traded the account before the engine started, and again while it runs. */
    @Test void tradesMadeByHandCountForTheLimitsAndThePhase() throws Exception {
        broker.books = byHand(1530.20);
        start();
        var tracker = runner.getCombinedLimits().tracker();
        assertThat(tracker.snapshot(clock.now).phaseProfit()).as("read before the first signal").isCloseTo(1530.20, org.assertj.core.api.Assertions.within(0.001));
        assertThat(tracker.snapshot(clock.now).handTradesToday()).isEqualTo(1);
        assertThat(runner.getAccountState().getCurrentBalance()).isCloseTo(51_530.20, org.assertj.core.api.Assertions.within(0.001));

        broker.books = byHand(-1000);
        runner.syncAccountBooks();
        live(30, INSIDE);
        live(60, ABOVE);
        trade(ABOVE);
        assertThat(broker.position).as("the day's loss limit was used up by hand: %s", broker.ops).isZero();
        assertThat(text()).contains("DAILY LOSS STOP");
    }

    @Test void theBooksAreLeftAloneWhileATradeIsOpen() throws Exception {
        openMomentum();
        broker.books = byHand(-1000);
        runner.syncAccountBooks();
        assertThat(runner.getCombinedLimits().tracker().snapshot(clock.now).phaseProfit()).isZero();
        assertThat(broker.position).isEqualTo(5);
    }
}
