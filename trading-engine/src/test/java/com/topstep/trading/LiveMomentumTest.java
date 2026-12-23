package com.topstep.trading;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.connector.BracketBroker;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.domain.RiskLimits;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.PositionClosedEvent;
import com.topstep.trading.event.SetupCancelledEvent;
import com.topstep.trading.event.StrategySignalEvent;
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
 * live.strategy=MOMENTUM on the real LiveEngineRunner, started through start(): replayed history, 30-minute seed, then
 * live candles on a fake broker. Made-up prices. The noise area today is 29999.97 to 30060.03 around an open of 30030.
 */
class LiveMomentumTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 14);
    private static final double INSIDE = 30030, ABOVE = 30100, BELOW = 29900;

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
        final List<Candle> replay = new ArrayList<>();
        List<Candle> history = days(14);
        @Override public void subscribeMarketData(String s, MarketDataListener l) {
            listeners.put(s, l);
            if (s.equals("MNQ")) replay.forEach(l::onCandle);
        }
        @Override public List<Candle> fetchThirtyMinuteBars(String symbol, int days) throws Exception {
            assertThat(symbol + days).isEqualTo("MNQ35");
            if (history == null) throw new java.io.IOException("rate limited");
            return history;
        }
    }

    /** Whole sessions before today, open 30000, every half hour closes 0.1% higher. */
    private static List<Candle> days(int n) {
        List<Candle> out = new ArrayList<>();
        for (LocalDate d = TODAY.minusDays(1); n > 0; d = d.minusDays(1)) {
            if (d.getDayOfWeek() == DayOfWeek.SATURDAY || d.getDayOfWeek() == DayOfWeek.SUNDAY) continue;
            n--;
            for (int s = 0; s < 13; s++) {
                out.add(new Candle("MNQ", d.atTime(LocalTime.of(9, 30).plusMinutes(30L * s)).atZone(NY).toInstant(),
                        s == 0 ? 30000 : 30030, 30030, 30000, 30030, 1000));
            }
        }
        return out;
    }

    private static Instant at(int minute) { return TODAY.atTime(9, 30).plusMinutes(minute).atZone(NY).toInstant(); }

    private static Candle candle(String symbol, int minute, double price) {
        return new Candle(symbol, at(minute), price, price, price, price, 10);
    }

    // ── set-up ──────────────────────────────────────────────────────────

    @BeforeEach void quiet() {
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        set("live.strategy", "MOMENTUM");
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

    /** Start with today's candles up to (not including) {@code from} replayed at these prices, then one live candle of every feed. */
    private void start(int from, double... replayPerSlot) throws Exception {
        for (int i = 0; i < from; i++) broker.replay.add(candle("MNQ", i, replayPerSlot[Math.min(i / 30, replayPerSlot.length - 1)]));
        broker.price = from == 0 ? INSIDE : broker.replay.get(from - 1).getClose();
        minute = from;
        clock.now = at(from).plusSeconds(5);
        runner = newRunner();
        runner.getEventBusForTest().subscribe(GateDecisionEvent.class, gates::add);
        runner.getEventBusForTest().subscribe(PositionClosedEvent.class, closed::add);
        Thread t = new Thread(runner::start, "live-momentum");
        t.setDaemon(true);
        t.start();
        for (long end = System.nanoTime() + 40_000_000_000L; !runner.isRunning(); Thread.sleep(5)) {
            assertThat(runner.getStartFailure()).isNull();
            assertThat(System.nanoTime()).as("engine starts").isLessThan(end);
        }
        clock.now = at(from).plusSeconds(61);
        for (String s : List.of("MES", "MGC")) broker.listeners.get(s).onCandle(candle(s, from, 5000));
    }

    private void start() throws Exception { start(20, INSIDE); }

    /** Live MNQ candles at one price up to 09:30 + {@code to} minutes. Nothing fills unless {@link #fill} is called. */
    private void live(int to, double price) {
        while (minute < to) one(price);
    }

    private void one(double price) {
        clock.now = at(minute).plusSeconds(61);
        broker.price = price;
        broker.listeners.get("MNQ").onCandle(candle("MNQ", minute++, price));
        settle();
    }

    private void settle() {
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        broker.deliver(null);
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        assertThat(broker.stops(OrderSide.SELL)).as("%s", broker.ops).isEqualTo(Math.max(0, broker.position));
        assertThat(broker.stops(OrderSide.BUY)).as("%s", broker.ops).isEqualTo(Math.max(0, -broker.position));
    }

    private void fill() {
        broker.trade(broker.price);
        settle();
    }

    /** Long one contract, opened by the 10:30 decision and filled. */
    private void openLong() throws Exception {
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        fill();
        assertThat(broker.position).as("%s", broker.ops).isEqualTo(1);
        assertThat(enginePosition()).isEqualTo(1);
    }

    private int enginePosition() {
        var p = runner.getAccountState().getPosition("MNQ");
        return p == null ? 0 : p.getQuantity();
    }

    private String text() { return log.toString(StandardCharsets.UTF_8); }

    /** Limits near the market; the targets rest 4% away. */
    private List<String> entries() {
        return broker.ops.stream().filter(o -> o.startsWith("PLACE") && o.contains(" LIMIT ")
                && Math.abs(Double.parseDouble(o.substring(o.indexOf('@') + 1)) - INSIDE) < 500).toList();
    }

    private List<String> markets() { return broker.ops.stream().filter(o -> o.startsWith("MARKET")).toList(); }

    private boolean flat() { return broker.position == 0 && broker.book.isEmpty() && enginePosition() == 0; }

    // ── trades ──────────────────────────────────────────────────────────

    @Test void aLongEntryGetsExactlyOneStopOfOneContractAndTheExitCancelsTheBracketAndCloses() throws Exception {
        start();
        assertThat(text()).contains("strategy   MOMENTUM (1 MNQ, stop 0.45% of price but at most $250, 14/14 days of history)")
                .doesNotContain("NO TRADES");
        live(30, INSIDE);
        assertThat(broker.ops).as("10:00: inside the noise area").isEmpty();
        live(59, ABOVE);
        assertThat(broker.ops).as("only the end of a half hour decides").isEmpty();
        live(60, ABOVE);
        assertThat(broker.ops).as("8 ticks through the market").containsExactly("PLACE 100 BUY LIMIT 1 @ 30102.0");
        fill();
        assertThat(broker.book.values().stream().map(r -> r.side + (r.type == BracketBroker.ORDER_TYPE_STOP ? " STOP " : " LIMIT ") + r.left
                + " @ " + r.price)).containsExactly("SELL STOP 1 @ 29977.25", "SELL LIMIT 1 @ 31306.0");
        live(90, 30070);   // still above the area and vwap
        assertThat(enginePosition()).isEqualTo(1);
        live(119, 30040);
        assertThat(markets()).isEmpty();
        live(120, 30040);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        assertThat(flat()).as("%s", broker.ops).isTrue();
        assertThat(entries()).hasSize(1);
        assertThat(text()).contains("[MOMENTUM] 10:30 close 30100.00 | upper 30060.03 | lower 29999.97 | vwap 30065.00 | have FLAT, want LONG -> enter",
                "11:30 close 30040.00", "have LONG, want FLAT -> close");
        assertThat(runner.getAccountState().getRealizedPnL()).isEqualTo((30040 - 30102) * 2.0);
    }

    @Test void aReversalClosesFirstAndEntersOnALaterCandleOnly() throws Exception {
        openLong();
        live(90, BELOW);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        assertThat(flat()).as("%s", broker.ops).isTrue();
        assertThat(entries()).as("same candle: only the close").hasSize(1);
        one(29890);
        assertThat(entries()).hasSize(2).last().asString().endsWith("SELL LIMIT 1 @ 29888.0");
        fill();
        assertThat(broker.position).isEqualTo(-1);
        assertThat(broker.stops(OrderSide.BUY)).isEqualTo(1);
    }

    @Test void aReversalWaitsForTheBrokerToBeFlatButNotLongerThanFiveMinutes() throws Exception {
        openLong();
        // Prices close to the lines: the losses of both trades must leave room for a third under the daily limit.
        broker.stale = new BracketBroker.BrokerPosition("MNQ", "C", true, 1, 30102);
        live(92, 29990);
        assertThat(entries()).as("the broker still shows the old position").hasSize(1);
        broker.stale = null;
        one(29990);
        assertThat(entries()).hasSize(2);
        fill();

        live(120, 30070);   // back to long
        broker.stale = new BracketBroker.BrokerPosition("MNQ", "C", false, 1, 29988);
        live(125, 30070);
        broker.stale = null;
        live(149, 30070);
        assertThat(entries()).as("window over %s", broker.ops).hasSize(2);
        live(150, 30070);
        assertThat(entries()).as("next decision").hasSize(3);
    }

    @Test void anUnfilledEntryIsCancelledAfterThreeCandlesAndNotRepeatedBeforeTheNextDecision() throws Exception {
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        live(62, 30150);
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(1);
        one(30150);
        assertThat(broker.book).isEmpty();
        assertThat(broker.ops).endsWith("CANCEL 100");
        live(89, 30150);
        assertThat(entries()).hasSize(1);
        live(90, 30150);
        assertThat(entries()).hasSize(2);
    }

    @Test void aStoppedOutTradeIsNotReopenedBeforeTheNextDecision() throws Exception {
        openLong();
        broker.trade(29977);
        settle();
        assertThat(flat()).isTrue();
        live(89, ABOVE);
        assertThat(entries()).hasSize(1);
        live(90, ABOVE);
        assertThat(entries()).hasSize(2);
        assertThat(runner.getAccountState().getTradesToday()).isEqualTo(1);
    }

    @Test void everythingIsClosedAtHalfPastThree() throws Exception {
        openLong();
        live(359, 30200);
        assertThat(markets()).isEmpty();
        live(360, 30200);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        live(385, 30200);
        assertThat(entries()).hasSize(1);
        assertThat(flat()).isTrue();
    }

    @Test void aCloseThatFailedIsRepeatedOnTheNextCandle() throws Exception {
        openLong();
        broker.failMarket = 1;
        clock.now = at(89).plusSeconds(61);
        live(89, INSIDE);
        broker.price = INSIDE;
        clock.now = at(90).plusSeconds(1);
        broker.listeners.get("MNQ").onCandle(candle("MNQ", minute++, INSIDE));
        assertThat(broker.position).isEqualTo(1);
        one(INSIDE);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        assertThat(flat()).isTrue();
    }

    @Test void aCloseWhoseAnswerWasLostIsNotSentTwice() throws Exception {
        openLong();
        live(89, INSIDE);
        broker.failMarket = 1;
        broker.price = INSIDE;
        clock.now = at(90).plusSeconds(1);
        broker.listeners.get("MNQ").onCandle(candle("MNQ", minute++, INSIDE));
        broker.position = 0;   // the order was executed although the call failed
        live(95, INSIDE);
        assertThat(markets()).isEmpty();
        assertThat(flat()).as("%s", broker.ops).isTrue();
    }

    // ── only one strategy trades ────────────────────────────────────────

    @Test void aV7SignalIsLoggedReleasedAndNeverTraded() throws Exception {
        start();
        live(30, INSIDE);
        StrategySignalEvent v7 = new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY,
                30030, 30015, 30090, "v7", TradeTier.TIER_4, 5, 4.0, null, false, at(29));
        assertThat(v7.getStrategy()).isEqualTo(LiveStrategy.V7);
        runner.getEventBusForTest().publish(v7);
        settle();
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("SHADOW") && g.getReason().contains("live.strategy=MOMENTUM"));
        assertThat(closed).hasSize(1).allMatch(c -> c.getPnl() == 0);

        live(60, ABOVE);
        assertThat(broker.limits(OrderSide.BUY)).isEqualTo(1);
        runner.getEventBusForTest().publish(new SetupCancelledEvent("MNQ", "invalidated", at(59)));
        settle();
        assertThat(broker.limits(OrderSide.BUY)).as("the end of a V7 setup leaves the momentum entry alone").isEqualTo(1);
    }

    @Test void byDefaultNothingOfMomentumExistsAndItsSignalsAreRefused() throws Exception {
        set("live.strategy", "V7");
        broker.history = null;   // would throw if it were asked for
        start();
        var field = LiveEngineRunner.class.getDeclaredField("momentum");
        field.setAccessible(true);
        assertThat(field.get(runner)).isNull();
        assertThat(text()).contains("  strategy   V7\n").doesNotContain("MOMENTUM (", "momentum history");
        live(61, ABOVE);
        runner.handleStrategySignal(new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY,
                30102, 30000, 31000, "momentum", TradeTier.TIER_2, 1, 4.0, null, false, at(60)).from(LiveStrategy.MOMENTUM));
        settle();
        assertThat(broker.ops).isEmpty();
    }

    @Test void anUnreadableStrategyOrAnUnsupportedSetupStopsTheStart() {
        clock.now = at(0);
        set("live.strategy", "MOMENTUN");
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class).hasMessageContaining("live.strategy='MOMENTUN'");
        set("live.strategy", "MOMENTUM");
        set("stdvote.symbols.active", "MGC");
        assertThatThrownBy(this::newRunner).hasMessageContaining("MNQ in stdvote.symbols.active");
        set("stdvote.symbols.active", "MNQ,MGC");
        set("scalp.enabled", "true");
        assertThatThrownBy(this::newRunner).hasMessageContaining("scalp.enabled=false");
    }

    // ── history, restart, holes ─────────────────────────────────────────

    @Test void replayedCandlesNeitherEnterNorCloseAnAdoptedPosition() throws Exception {
        broker.position = 1;
        broker.average = 30102;
        broker.price = 30090;
        start(95, INSIDE, ABOVE, BELOW, INSIDE);   // the replay contains a long signal at 10:30 and a short one at 11:00
        assertThat(broker.ops).isEmpty();
        one(INSIDE);
        assertThat(broker.ops).as("only the stop of the adopted position").containsExactly("PLACE 100 SELL STOP 1 @ 29977.0");
        live(119, 30045);
        assertThat(enginePosition()).isEqualTo(1);
        assertThat(markets()).isEmpty();
        live(120, 30045);
        assertThat(markets()).as("the first live decision manages it").containsExactly("MARKET SELL 1");
        assertThat(flat()).isTrue();
    }

    @Test void aPositionAdoptedAfterHalfPastThreeIsClosedOnTheFirstLiveCandle() throws Exception {
        broker.position = -1;
        broker.average = 29950;
        broker.price = BELOW;
        start(362, BELOW);
        assertThat(markets()).isEmpty();
        one(BELOW);
        assertThat(markets()).containsExactly("MARKET BUY 1");
    }

    @Test void withoutEnoughHistoryTheEngineStartsButMomentumDoesNotTrade() throws Exception {
        broker.history = days(9);
        start();
        assertThat(text()).contains("9/14 days of history) MISSING HISTORY", "!! NO TRADES");
        live(90, ABOVE);
        assertThat(broker.ops).isEmpty();
        assertThat(text().split("NO DECISIONS today: only 9/14 days of history", -1)).as("logged once").hasSize(2);
    }

    @Test void aFailedHistoryRequestDoesNotStopTheStart() throws Exception {
        broker.history = null;
        start();
        assertThat(text()).contains("0/14 days of history) MISSING HISTORY");
        live(60, ABOVE);
        assertThat(broker.ops).isEmpty();
    }

    @Test void aHoleInTodaysCandlesMeansNoEntryButAnOpenPositionStillLeavesAtHalfPastThree() throws Exception {
        openLong();
        live(90, ABOVE);
        minute = 98;   // eight minutes missing
        live(120, BELOW);
        live(150, BELOW);
        assertThat(markets()).isEmpty();
        assertThat(text()).contains("NO DECISIONS today: today's candles have a hole in the half hour from 11:00");
        live(360, 30000);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        assertThat(entries()).hasSize(1);
    }

    @Test void aDecisionOlderThanFiveMinutesIsNotActedOn() throws Exception {
        start();
        live(30, INSIDE);
        live(58, ABOVE);
        minute = 62;   // four candles missing: the 10:30 decision comes from a 10:27 candle, at 10:33
        one(ABOVE);
        live(89, ABOVE);
        assertThat(broker.ops).isEmpty();
        broker.price = ABOVE;
        clock.now = at(89).plusSeconds(400);   // the whole candle comes late
        broker.listeners.get("MNQ").onCandle(candle("MNQ", minute++, ABOVE));
        settle();
        assertThat(broker.ops).isEmpty();
        assertThat(text()).doesNotContain("want LONG", "NO DECISIONS");
    }

    // ── safety ──────────────────────────────────────────────────────────

    @Test void whilePausedThereAreExitsButNoEntries() throws Exception {
        openLong();
        runner.pause();
        live(90, BELOW);
        assertThat(markets()).containsExactly("MARKET SELL 1");
        live(125, BELOW);
        assertThat(entries()).as("no reversal, no new short").hasSize(1);
        runner.resume();
        live(150, BELOW);
        assertThat(entries()).hasSize(2);
    }

    @Test void pauseFlattenAndKillSwitchCancelARestingEntry() throws Exception {
        start();
        live(30, INSIDE);
        live(60, ABOVE);
        runner.pause();
        settle();
        assertThat(broker.book).isEmpty();
        runner.resume();
        live(90, ABOVE);
        runner.flattenAllPositions("test");
        settle();
        assertThat(broker.book).isEmpty();
        live(120, ABOVE);
        assertThat(entries()).hasSize(3);
        runner.activateKillSwitch("test");
        settle();
        assertThat(broker.book).isEmpty();
        live(180, ABOVE);
        assertThat(entries()).hasSize(3);
        assertThat(markets()).isEmpty();
    }

    @Test void aSilentFeedClosesThePositionAfterTenMinutes() throws Exception {
        openLong();
        Instant last = clock.now;
        clock.now = last.plusSeconds(599);
        runner.checkMomentumFeed();
        settle();
        assertThat(markets()).isEmpty();
        clock.now = last.plusSeconds(600);
        runner.checkMomentumFeed();
        settle();
        assertThat(markets()).containsExactly("MARKET SELL 1");
        clock.now = last.plusSeconds(1300);
        runner.checkMomentumFeed();
        assertThat(markets()).hasSize(1);
        assertThat(flat()).isTrue();
    }

    @Test void theStopNeverRisksMoreThanTheBudgetAndATooSmallBudgetMeansNoTrade() throws Exception {
        start();
        live(30, INSIDE);
        runner.setRiskLimits(withRiskPerTrade(100));
        live(60, ABOVE);
        assertThat(broker.ops).isEmpty();
        assertThat(text()).contains("no entry: $100 a trade allows a stop of only 49.75 points");
        runner.setRiskLimits(withRiskPerTrade(200));
        live(90, ABOVE);
        fill();
        double stop = broker.book.values().stream().filter(r -> r.type == BracketBroker.ORDER_TYPE_STOP).findFirst().orElseThrow().price;
        assertThat((30102 - stop) * 2).isEqualTo(199.5);
    }

    private static RiskLimits withRiskPerTrade(double dollars) {
        RiskLimits l = RiskLimits.topstep50k();
        return RiskLimits.builder().maxDailyLoss(l.getMaxDailyLoss()).maxLossLimit(l.getMaxLossLimit()).profitTarget(l.getProfitTarget())
                .maxContracts(l.getMaxContracts()).maxTotalContracts(l.getMaxTotalContracts()).riskPerTrade(dollars)
                .rrFloor(l.getRrFloor()).rrCeiling(l.getRrCeiling()).flattenByTime(l.getFlattenByTime()).build();
    }

    @Test void theNewsPauseStopsEntriesOnly() throws Exception {
        set("advisor.news.mode", "ACTIVE");
        set("news.calendarFile", dir.resolve("news.csv").toString());
        Files.writeString(dir.resolve("news.csv"), "date,time,name,currency,impact,category,forecast,actual,previous,unit\n"
                + "2026-10-14,10:30,Consumer Price Index,USD,HIGH,INFLATION,0.3,,0.2,%\n"
                + "2026-10-14,11:30,Consumer Price Index,USD,HIGH,INFLATION,0.3,,0.2,%\n");
        start();
        live(30, INSIDE);
        live(65, ABOVE);
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("NEWS"));
        live(90, ABOVE);
        fill();
        assertThat(broker.position).isEqualTo(1);
        live(120, INSIDE);
        assertThat(markets()).as("an exit during the pause").containsExactly("MARKET SELL 1");
    }
}
