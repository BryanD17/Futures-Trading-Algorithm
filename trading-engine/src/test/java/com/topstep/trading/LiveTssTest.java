package com.topstep.trading;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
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
import java.time.Instant;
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
 * V8: {@code live.strategy=TSS} on the real LiveEngineRunner, started through start(), on a fake broker. Sunday
 * 4 October 2026, 20:00 ET (= 2026-10-05T00:00Z) opens Monday's Asia window. In SHADOW mode the broker must never
 * see an order; the would-be trade is booked all the same.
 */
class LiveTssTest {

    private static final Instant ASIA = Instant.parse("2026-10-05T00:00:00Z");
    private static final double P = 30000;

    @TempDir Path dir;
    private final Broker broker = new Broker();
    private final MovingClock clock = new MovingClock();
    private final List<GateDecisionEvent> gates = new CopyOnWriteArrayList<>();
    private final Map<String, String> saved = new LinkedHashMap<>();
    private final PrintStream console = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private LiveEngineRunner runner;

    private static final class MovingClock extends Clock {
        volatile Instant now;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class Broker extends LadderHarness.FakeBroker {
        final Map<String, MarketDataListener> listeners = new ConcurrentHashMap<>();
        @Override public void subscribeMarketData(String s, MarketDataListener l) { listeners.put(s, l); }
        @Override public List<Candle> fetchThirtyMinuteBars(String symbol, int days) { return new ArrayList<>(); }
    }

    @BeforeEach void quiet() {
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        set("live.strategy", "TSS");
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

    private void start() throws Exception {
        broker.price = P;
        clock.now = ASIA.plusSeconds(5);
        runner = newRunner();
        runner.getEventBusForTest().subscribe(GateDecisionEvent.class, gates::add);
        Thread t = new Thread(runner::start, "live-tss");
        t.setDaemon(true);
        t.start();
        for (long end = System.nanoTime() + 40_000_000_000L; !runner.isRunning(); Thread.sleep(5)) {
            assertThat(runner.getStartFailure()).isNull();
            assertThat(System.nanoTime()).as("engine starts").isLessThan(end);
        }
        clock.now = ASIA.plusSeconds(61);
        for (String s : List.of("MES", "MGC")) broker.listeners.get(s).onCandle(new Candle(s, ASIA, 5000, 5000, 5000, 5000, 10));
    }

    private void candle(int minute, double open, double high, double low, double close) {
        Instant at = ASIA.plusSeconds(60L * minute);
        clock.now = at.plusSeconds(61);
        broker.price = close;
        broker.listeners.get("MNQ").onCandle(new Candle("MNQ", at, open, high, low, close, 10));
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        broker.deliver(null);
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
    }

    private String text() { return log.toString(StandardCharsets.UTF_8); }

    @Test void inShadowModeAWholeTradeIsBookedAndTheBrokerSeesNoOrder() throws Exception {
        start();
        assertThat(text()).contains("strategy   TSS (20 MNQ, target $500 / stop $1,667 a trade, windows ASIA_OPEN+LONDON_OPEN, mode SHADOW, day cap $1,500, stops after 1 loss)",
                "TSS in mode SHADOW sends nothing at all", "entry      one limit order (no ladder)")
                .doesNotContain("MOMENTUM (");
        for (int m = 0; m < 4; m++) candle(m, P, P, P, P);
        candle(4, P, P + 10, P, P + 10);
        assertThat(text()).contains("[TSS] SHADOW ASIA_OPEN leg 1 (20:00) close 30010.00 vs window open 30000.00 -> LONG 20 MNQ at the market, target 12.50 points ($500), stop 41.75 points ($1,670) (no order is sent)");
        candle(5, P + 10, P + 10, P + 10, P + 10);
        candle(6, P + 10, P + 23, P + 10, P + 20);
        assertThat(text()).contains("[TSS] SHADOW ASIA_OPEN leg 1 (20:00) TARGET 30010.25 -> 30022.75: +$500.00, day +$500.00 after 1 trade(s), 0 loss(es)");
        assertThat(broker.ops).as("no placeOrder of any kind").isEmpty();
        assertThat(broker.book).isEmpty();
        assertThat(broker.position).isZero();
        assertThat(runner.getAccountState().getRealizedPnL()).isZero();
        assertThat(runner.getAccountState().getPositions()).isEmpty();
        assertThat(gates).extracting(GateDecisionEvent::getGate).contains("SHADOW_ENTRY", "SHADOW_EXIT");
        assertThat(gates).filteredOn(g -> g.getGate().startsWith("SHADOW_")).allMatch(g -> g.getReason().startsWith("TSS A SHADOW: "));
        assertThat(Files.readString(dir.resolve("tss.A.state"))).contains("dayPnl=500.0", "mode=SHADOW", "trades=1");
        assertThat(Files.readAllLines(dir.resolve("tss.A.trades.csv"))).hasSize(2);
        var field = LiveEngineRunner.class.getDeclaredField("momentum");
        field.setAccessible(true);
        assertThat(field.get(runner)).as("no momentum trader under TSS").isNull();
    }

    @Test void aV7SignalIsOnlyLoggedUnderTss() throws Exception {
        start();
        candle(0, P, P, P, P);
        runner.getEventBusForTest().publish(new StrategySignalEvent(StrategySignalEvent.SignalType.LONG_ENTRY, "MNQ", OrderSide.BUY,
                P, P - 15, P + 60, "v7", TradeTier.TIER_4, 5, 4.0, null, false, ASIA));
        assertThat(runner.getEventBusForTest().awaitIdle(10_000)).isTrue();
        broker.deliver(null);
        assertThat(broker.ops).isEmpty();
        assertThat(gates).anyMatch(g -> g.getGate().equals("SHADOW") && g.getReason().contains("live.strategy=TSS"));
    }

    @Test void liveModeAtTwentyContractsRefusesToStartOnTheDefaultAccountRails() {
        set("tss.mode", "LIVE");
        clock.now = ASIA;
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tss.mode=LIVE: one stop risks $1670").hasMessageContaining("daily loss limit of $1000");
    }

    @Test void anUnreadableTssValueStopsTheStart() {
        set("tss.contracts", "many");
        clock.now = ASIA;
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.contracts='many' is not a whole number");
        set("tss.contracts", "0");
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.contracts=0 must be 1 to 50");
        set("tss.contracts", "20");
        set("tss.windows", "ASIA_OPEN,TOKYO");
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class).hasMessageContaining("TOKYO");
        set("tss.windows", "ASIA_OPEN");
        set("tss.mode", "DRY_RUN");
        assertThatThrownBy(this::newRunner).isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.mode='DRY_RUN' is not one of [SHADOW, LIVE]");
    }
}
