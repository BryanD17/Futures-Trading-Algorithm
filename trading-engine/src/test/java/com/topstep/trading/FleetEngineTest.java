package com.topstep.trading;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.connector.MarketDataListener;
import com.topstep.trading.connector.TradingConnector;
import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.fleet.AccountAccess;
import com.topstep.trading.fleet.AccountClass;
import com.topstep.trading.fleet.AccountConfig;
import com.topstep.trading.fleet.AccountRegistry;
import com.topstep.trading.fleet.Fleet;
import com.topstep.trading.fleet.FleetLedger;
import com.topstep.trading.fleet.HedgeEvent;
import com.topstep.trading.fleet.HedgeInterlock;
import com.topstep.trading.fleet.Side;
import com.topstep.trading.fleet.StrategyKind;
import com.topstep.trading.strategy.TradeTier;
import com.topstep.trading.strategy.stdvote.ScalpConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
 * V8 end to end (docs/v8/MULTI_ACCOUNT_SPEC.md section 8): the real {@link FleetEngineRunner} with two accounts on two
 * fake brokers, A = MM (today's COMBINED path) and B = TSS, the fleet ledger fed by a scripted view of every account
 * under the login. Invariants: (a) no opposing positions across the accounts, ever; (b) a manual opposing position on a
 * third account is detected, the managed side flattened, entries paused until acknowledged; (c) a stale ledger blocks
 * entries and never exits; (d) a strategy change on a non-flat account is refused and applied at the next tick once
 * flat; (e) the single-account configuration is untouched. TSS in SHADOW sends nothing (invariant 5); one refused id
 * stops the start (invariant 6).
 */
class FleetEngineTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    /** Monday 5 October 2026, 20:00 ET: Tuesday's Asia window. */
    private static final Instant ASIA = Instant.parse("2026-10-06T00:00:00Z");
    /** Tuesday 6 October 2026, 10:00 ET: inside MM's window. */
    private static final Instant NY_AM = Instant.parse("2026-10-06T14:00:00Z");
    private static final double P = 30000;
    private static final String ID_A = "PRACTICE-A", ID_B = "PRACTICE-B", ID_C = "PRACTICE-C";

    @TempDir Path dir;
    private final MovingClock clock = new MovingClock();
    private final Broker a = new Broker(), b = new Broker();
    private final Map<String, String> saved = new LinkedHashMap<>();
    private final PrintStream console = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();
    private final List<GateDecisionEvent> gatesA = new CopyOnWriteArrayList<>();
    private final List<GateDecisionEvent> gatesB = new CopyOnWriteArrayList<>();
    /** Other accounts under the login (a hand trade on a third account). */
    private volatile List<FleetLedger.AccountSnapshot> others = List.of();
    private volatile Map<String, AccountClass> verified;
    private volatile String refuse;
    private Fleet fleet;
    private FleetEngineRunner runner;
    private Thread thread;

    private static final class MovingClock extends Clock {
        volatile Instant now = ASIA;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId z) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class Broker extends LadderHarness.FakeBroker {
        final Map<String, MarketDataListener> listeners = new ConcurrentHashMap<>();
        List<Candle> history = new ArrayList<>();
        @Override public void subscribeMarketData(String s, MarketDataListener l) { listeners.put(s, l); }
        @Override public List<Candle> fetchThirtyMinuteBars(String symbol, int days) { return history; }
        int marketOrders() { return (int) ops.stream().filter(o -> o.startsWith("MARKET")).count(); }
        int placed() { return (int) ops.stream().filter(o -> o.startsWith("PLACE")).count(); }
    }

    @BeforeEach void quiet() {
        System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8));
        set("accounts.keys", "A,B");
        set("accounts.A.id", ID_A);
        set("accounts.A.strategy", "MM");
        set("accounts.B.id", ID_B);
        set("accounts.B.strategy", "TSS");
        set("ote.stats.file", dir.resolve("ote").toString());
        set("profile.sim.file", dir.resolve("profiles").toString());
        a.history = days(LocalDate.of(2026, 10, 6), 14);
    }

    @AfterEach void stop() {
        try {
            if (runner != null) runner.emergencyShutdown("test over");
            if (thread != null) thread.join(20_000);
            EngineFacade.getInstance().stop();
            EngineFacade.getInstance().setFleet(null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            System.setOut(console);
            saved.forEach((k, v) -> { if (v == null) System.clearProperty(k); else System.setProperty(k, v); });
            EngineConfig.reset();
            AccountAccess.resetForTests();
            com.topstep.trading.event.EngineTelemetry.resetForTests();
        }
    }

    private void set(String key, String value) {
        if (!saved.containsKey(key)) saved.put(key, System.getProperty(key));
        System.setProperty(key, value);
    }

    private String text() { return log.toString(StandardCharsets.UTF_8); }

    /** The real MNQ week (21-28 September 2026), a flat JSON array of {t,o,h,l,c,v}; read without a JSON library. */
    private static List<Candle> tape() throws Exception {
        try (java.io.InputStream in = FleetEngineTest.class.getResourceAsStream("/tape/real_MNQ_1m.json")) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                    "\"t\":\\s*\"([^\"]+)\",\\s*\"o\":\\s*([0-9.]+),\\s*\"h\":\\s*([0-9.]+),\\s*\"l\":\\s*([0-9.]+),\\s*\"c\":\\s*([0-9.]+),\\s*\"v\":\\s*([0-9]+)").matcher(json);
            List<Candle> out = new ArrayList<>();
            while (m.find()) {
                out.add(new Candle("MNQ", Instant.parse(m.group(1)), Double.parseDouble(m.group(2)), Double.parseDouble(m.group(3)),
                        Double.parseDouble(m.group(4)), Double.parseDouble(m.group(5)), Long.parseLong(m.group(6))));
            }
            assertThat(out).hasSize(7830);
            return out;
        }
    }

    private static List<Candle> days(LocalDate today, int n) {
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

    // ── the fleet on two fake brokers ───────────────────────────────────

    private TradingConnector connectorFor(AccountConfig account) {
        return switch (account.key()) {
            case "A" -> a;
            case "B" -> b;
            default -> throw new IllegalStateException("no broker for " + account.key());
        };
    }

    /** What {@code fetchFleetSnapshots} would say: every account under the login, from the brokers' books. */
    private List<FleetLedger.AccountSnapshot> snapshots() {
        List<FleetLedger.AccountSnapshot> out = new ArrayList<>();
        out.add(snapshot(ID_A, a));
        out.add(snapshot(ID_B, b));
        out.addAll(others);
        return out;
    }

    private FleetLedger.AccountSnapshot snapshot(String id, Broker broker) {
        Instant now = clock.instant();
        List<FleetLedger.LedgerPosition> ps = new ArrayList<>();
        if (broker.position != 0) ps.add(new FleetLedger.LedgerPosition("MNQ", Side.ofLong(broker.position > 0), Math.abs(broker.position), broker.average, now));
        List<FleetLedger.LedgerOrder> os = new ArrayList<>();
        for (LadderHarness.Resting r : broker.book.values()) {
            if (r.type == com.topstep.trading.connector.BracketBroker.ORDER_TYPE_STOP) continue;
            boolean reduces = broker.position != 0 && (broker.position > 0) != (r.side == OrderSide.BUY);
            if (reduces) continue;
            os.add(new FleetLedger.LedgerOrder(r.id, "MNQ", Side.of(r.side), r.left, now));
        }
        return new FleetLedger.AccountSnapshot(id, id, true, ps, os, now, FleetLedger.Source.API);
    }

    private static FleetLedger.AccountSnapshot manual(String id, Side side, int qty, Instant now) {
        return new FleetLedger.AccountSnapshot(id, id, false, List.of(new FleetLedger.LedgerPosition("MNQ", side, qty, P, now)), List.of(), now,
                FleetLedger.Source.API);
    }

    private void reconcile() { fleet.reconcileOnce(this::snapshots); }

    private void start(Instant at) throws Exception {
        clock.now = at.plusSeconds(5);
        a.price = b.price = P;
        EngineConfig.reset();
        AccountAccess.resetForTests();
        fleet = Fleet.create(EngineConfig.current(), () -> "", dir, clock);
        EngineFacade.getInstance().setFleet(fleet);
        runner = new FleetEngineRunner(fleet, null, 50_000, ScalpConfig.activeRiskLimits(), clock, dir, this::connectorFor, null, ids -> {
            verified = ids;
            if (refuse != null) throw new java.io.IOException(refuse);
        });
        thread = new Thread(runner::start, "fleet-test");
        thread.setDaemon(true);
        thread.start();
        for (long end = System.nanoTime() + 120_000_000_000L; !runner.isRunning() && runner.getStartFailure() == null; Thread.sleep(5)) {
            assertThat(System.nanoTime()).as("fleet starts").isLessThan(end);
        }
    }

    /** Started, and every feed of A is live (B needs MNQ only). */
    private void startLive(Instant at) throws Exception {
        start(at);
        assertThat(runner.getStartFailure()).isNull();
        runnerOf("A").getEventBusForTest().subscribe(GateDecisionEvent.class, gatesA::add);
        runnerOf("B").getEventBusForTest().subscribe(GateDecisionEvent.class, gatesB::add);
        clock.now = at.plusSeconds(61);
        for (String s : List.of("MES", "MGC")) a.listeners.get(s).onCandle(new Candle(s, at, 5000, 5000, 5000, 5000, 10));
        reconcile();
    }

    private LiveEngineRunner runnerOf(String key) {
        LiveEngineRunner r = runner.runnerOf(key);
        assertThat(r).as("runner of " + key).isNotNull();
        return r;
    }

    /** Both engines idle, every broker callback delivered, every contract of A has its stop. */
    private void settle() {
        for (String k : runner.runningKeys()) assertThat(runnerOf(k).getEventBusForTest().awaitIdle(10_000)).isTrue();
        a.deliver(null);
        b.deliver(null);
        for (String k : runner.runningKeys()) assertThat(runnerOf(k).getEventBusForTest().awaitIdle(10_000)).isTrue();
        assertThat(a.stops(OrderSide.SELL)).as("%s", a.ops).isEqualTo(Math.max(0, a.position));
        assertThat(a.stops(OrderSide.BUY)).as("%s", a.ops).isEqualTo(Math.max(0, -a.position));
        assertThat(b.stops(OrderSide.SELL)).as("%s", b.ops).isEqualTo(Math.max(0, b.position));
        assertThat(b.stops(OrderSide.BUY)).as("%s", b.ops).isEqualTo(Math.max(0, -b.position));
    }

    /** One MNQ candle to both accounts, then the fleet reconcile, then invariant (a). */
    private void candle(Instant at, double open, double high, double low, double close) {
        clock.now = at.plusSeconds(61);
        a.price = b.price = close;
        Candle c = new Candle("MNQ", at, open, high, low, close, 10);
        a.listeners.get("MNQ").onCandle(c);
        if (b.listeners.containsKey("MNQ")) b.listeners.get("MNQ").onCandle(c);
        settle();
        reconcile();
        settle();
        assertNoHedge();
    }

    private void candle(Instant at, double price) { candle(at, price, price, price, price); }

    /** Invariant (a): no two accounts hold opposite sides of one group. */
    private void assertNoHedge() {
        List<Map.Entry<String, FleetLedger.LedgerPosition>> all = fleet.ledger().positionsExcept(null);
        for (int i = 0; i < all.size(); i++) {
            for (int j = i + 1; j < all.size(); j++) {
                var x = all.get(i);
                var y = all.get(j);
                if (x.getKey().equals(y.getKey())) continue;
                assertThat(x.getValue().side() == y.getValue().side() || !fleet.interlock().settings().groupOf(x.getValue().root()).contains(y.getValue().root()))
                        .as("opposing positions: %s %s vs %s %s", x.getKey(), x.getValue(), y.getKey(), y.getValue()).isTrue();
            }
        }
        assertThat((a.position > 0 && b.position < 0) || (a.position < 0 && b.position > 0)).as("brokers A %d / B %d", a.position, b.position).isFalse();
    }

    private StrategySignalEvent v7(double entry, double stop, double target, Instant at) {
        boolean isLong = stop < entry;
        return new StrategySignalEvent(isLong ? StrategySignalEvent.SignalType.LONG_ENTRY : StrategySignalEvent.SignalType.SHORT_ENTRY,
                "MNQ", isLong ? OrderSide.BUY : OrderSide.SELL, entry, stop, target, "v7", TradeTier.TIER_4, 1, 4.0, null, false, at);
    }

    /** A V7 long on account A fills 5 MNQ at the fake broker (model 1's size for a 15-point stop). */
    private void openLongOnA(Instant at) {
        candle(at, P);
        runnerOf("A").getEventBusForTest().publish(v7(P, P - 15, P + 60, at));
        settle();
        a.trade(P);
        settle();
        assertThat(a.position).as("%s", a.ops).isEqualTo(5);
        reconcile();
        FleetLedger.AccountSnapshot ledgerA = fleet.ledger().snapshot(ID_A);
        assertThat(ledgerA).isNotNull();
        assertThat(ledgerA.position("MNQ").side()).isEqualTo(Side.LONG);
        assertThat(ledgerA.position("MNQ").qty()).isEqualTo(5);
    }

    private List<HedgeEvent.Kind> kinds() { return fleet.interlock().events(500).stream().map(HedgeEvent::kind).toList(); }

    // ── the tests ───────────────────────────────────────────────────────

    @Test
    @DisplayName("boot: both accounts verified, A runs MM with combined.A.state, B runs TSS in SHADOW, the views are live")
    void boot() throws Exception {
        startLive(ASIA);
        assertThat(verified).containsOnlyKeys(ID_A, ID_B).containsValue(AccountClass.PRACTICE);
        assertThat(runner.runningKeys()).containsExactlyInAnyOrder("A", "B");
        assertThat(runnerOf("A").fleetAccount().strategy()).isEqualTo(StrategyKind.MM);
        assertThat(runnerOf("B").fleetAccount().strategy()).isEqualTo(StrategyKind.TSS);
        assertThat(runnerOf("B").fleetMode()).isEqualTo("SHADOW");
        assertThat(runnerOf("A").getCombinedLimits().tracker().path()).isEqualTo(dir.resolve("combined.A.state"));
        assertThat(text()).contains("account B runs TSS only: no V7 stack", "✓ account A runs MM (LIVE)", "✓ account B runs TSS (SHADOW)",
                "Every account id verified (2)");
        assertThat(a.listeners).containsKeys("MNQ", "MES", "MGC");
        assertThat(b.listeners.keySet()).as("the TSS account needs MNQ only").containsExactly("MNQ");
        var views = fleet.views();
        assertThat(views).extracting(v -> v.key()).containsExactly("A", "B");
        assertThat(views.get(0).mode()).isEqualTo("LIVE");
        assertThat(views.get(1).mode()).isEqualTo("SHADOW");
        assertThat(views.get(0).balance()).isEqualTo(50_000);
        assertThat(views.get(0).status().name()).isEqualTo("FLAT");
        assertThat(fleet.interlock().status().stale()).as("reconciled").isFalse();
        var today = runner.strategiesToday();
        assertThat(today).extracting(m -> m.get("strategy")).containsExactly("MM", "TSS");
        assertThat(today.get(0).get("accounts")).isEqualTo(List.of("A"));
        assertThat(today.get(1).get("accounts")).isEqualTo(List.of("B"));
    }

    @Test
    @DisplayName("invariant 6: one refused id stops the start before any account trades")
    void aRefusedIdStopsTheStart() throws Exception {
        refuse = "ACCOUNT REFUSED '" + ID_B + "': not among the active accounts of this login";
        start(ASIA);
        assertThat(runner.getStartFailure()).contains("ACCOUNT REFUSED");
        assertThat(runner.isRunning()).isFalse();
        assertThat(runner.runningKeys()).isEmpty();
        assertThat(a.listeners).as("nothing subscribed, nothing traded").isEmpty();
        assertThat(a.ops).isEmpty();
        assertThat(b.ops).isEmpty();
    }

    @Test
    @DisplayName("two MM accounts are refused: model 1's V7 stack runs on one account per engine")
    void twoMmAccountsAreRefused() throws Exception {
        set("accounts.B.strategy", "MM");
        start(ASIA);
        assertThat(runner.getStartFailure()).contains("are all MM");
        assertThat(a.ops).isEmpty();
    }

    @Test
    @DisplayName("(a) the tape week: MM on A and TSS SHADOW on B never hold opposite sides, and B sends nothing (invariant 5)")
    void theTapeWeek() throws Exception {
        List<Candle> tape = tape();
        a.history = days(LocalDate.of(2026, 9, 21), 14);
        startLive(tape.get(0).getTimestamp());
        for (Candle c : tape) candle(c.getTimestamp(), c.getOpen(), c.getHigh(), c.getLow(), c.getClose());
        assertThat(b.ops).as("TSS in SHADOW sends no order of any kind").isEmpty();
        assertThat(b.position).isZero();
        List<com.topstep.trading.domain.Trade> shadow = runnerOf("B").tssShadowTrades();
        assertThat(shadow).as("the week books shadow trades").isNotEmpty();
        assertThat(shadow).allMatch(t -> t.getNotes().contains("SHADOW"));
        assertThat(kinds()).doesNotContain(HedgeEvent.Kind.HEDGE_DETECTED, HedgeEvent.Kind.AUTO_FLATTEN);
        assertThat(gatesB).extracting(GateDecisionEvent::getGate).contains("SHADOW_ENTRY", "SHADOW_EXIT");
        assertThat(gatesB).filteredOn(g -> g.getGate().startsWith("SHADOW_")).allMatch(g -> g.getReason().startsWith("TSS B SHADOW: "));
        assertThat(Files.exists(dir.resolve("tss.B.state"))).isTrue();
        assertThat(Files.exists(dir.resolve("tss-phase.B.state"))).isTrue();
        assertThat(Files.readString(dir.resolve("tss.B.state"))).contains("mode=SHADOW", "account=B");
        var views = fleet.views();
        assertThat(views.get(1).phaseProfit()).as("B's shadow dollars reach the fleet view").isNotZero();
        var tss = runner.strategiesToday().get(1);
        assertThat(tss.get("strategy")).isEqualTo("TSS");
        @SuppressWarnings("unchecked") List<Map<String, Object>> legs = (List<Map<String, Object>>) tss.get("legs");
        assertThat(legs).as("today's legs on the tile").isNotEmpty();
        assertThat(legs).allMatch(l -> Boolean.TRUE.equals(l.get("shadow")));
        assertThat(text()).doesNotContain("HEDGE_DETECTED");
    }

    @Test
    @DisplayName("(a) TSS LIVE on B is refused against an opposing position on A, and a V7 short on A is refused against B's long")
    void opposingEntriesAreBlockedBothWays() throws Exception {
        set("tss.mode", "LIVE");
        set("hedge.window.MM", "00:00-23:59");
        startLive(ASIA.minusSeconds(900));
        assertThat(runnerOf("B").fleetMode()).isEqualTo("LIVE");
        // A holds a long of its own (a V7 entry filled at the fake broker, with its stop)
        openLongOnA(ASIA.minusSeconds(840));
        for (int m = -13; m < 0; m++) candle(ASIA.plusSeconds(60L * m), P);
        // Asia leg 1: the signal candle closes below the window's open, B wants SHORT
        for (int m = 0; m < 4; m++) candle(ASIA.plusSeconds(60L * m), P);
        candle(ASIA.plusSeconds(60L * 4), P, P, P - 10, P - 10);
        assertThat(gatesB).extracting(GateDecisionEvent::getGate).contains("TSS_SKIP_GATE");
        assertThat(text()).contains("SKIPPED (GATE)", "would hedge against A (LONG 5 MNQ)");
        assertThat(b.ops).as("no order on B").isEmpty();
        assertThat(kinds()).contains(HedgeEvent.Kind.HEDGE_BLOCK).doesNotContain(HedgeEvent.Kind.HEDGE_DETECTED);

        // A is flat again (the dashboard's Flatten); leg 2 closes above the window's open, B goes LONG for real
        fleet.flatten("A", "test");
        settle();
        assertThat(a.position).isZero();
        for (int m = 5; m < 19; m++) candle(ASIA.plusSeconds(60L * m), P + 5);
        candle(ASIA.plusSeconds(60L * 19), P + 5, P + 15, P + 5, P + 15);
        assertThat(b.placed()).as("%s", b.ops).isEqualTo(1);
        assertThat(gatesB).extracting(GateDecisionEvent::getGate).contains("TSS_ENTRY");
        b.trade(P + 15);
        settle();
        assertThat(b.position).isEqualTo(20);
        candle(ASIA.plusSeconds(60L * 20), P + 15);
        assertThat(fleet.ledger().snapshot(ID_B).position("MNQ").side()).isEqualTo(Side.LONG);

        // now a V7 short on A: the interlock says no, nothing is placed on A
        int placedOnA = a.placed();
        runnerOf("A").getEventBusForTest().publish(v7(P + 15, P + 30, P - 45, ASIA.plusSeconds(60L * 20)));
        settle();
        assertThat(gatesA).anyMatch(g -> g.getGate().equals("HEDGE") && g.getReason().contains("would hedge against B"));
        assertThat(a.placed()).isEqualTo(placedOnA);
        assertThat(a.position).isZero();
        assertNoHedge();
        // the same side is not a hedge
        runnerOf("A").getEventBusForTest().publish(v7(P + 15, P, P + 75, ASIA.plusSeconds(60L * 20)));
        settle();
        assertThat(gatesA).noneMatch(g -> g.getGate().equals("HEDGE") && g.getReason().contains("same side"));
        assertThat(kinds()).contains(HedgeEvent.Kind.SAME_SIDE);
    }

    @Test
    @DisplayName("(b) a manual opposing position on a third account: HEDGE_DETECTED, A auto-flattened, entries paused until acknowledged")
    void aHedgeOnAThirdAccountIsDetectedFlattenedAndPaused() throws Exception {
        startLive(NY_AM);
        openLongOnA(NY_AM);
        int marketBefore = a.marketOrders();
        others = List.of(manual(ID_C, Side.SHORT, 2, clock.instant()));
        reconcile();
        settle();
        assertThat(kinds()).contains(HedgeEvent.Kind.HEDGE_DETECTED, HedgeEvent.Kind.AUTO_FLATTEN);
        assertThat(fleet.interlock().isDetected()).isTrue();
        assertThat(fleet.interlock().isPaused()).isTrue();
        assertThat(a.marketOrders()).as("the managed side was flattened: %s", a.ops).isEqualTo(marketBefore + 1);
        assertThat(a.position).isZero();
        assertThat(a.book).as("its stop went with it").isEmpty();
        HedgeInterlock.Decision blocked = fleet.interlock().check("B", "MNQ", Side.LONG);
        assertThat(blocked.allowed()).isFalse();
        assertThat(blocked.reason()).contains("fleet entries paused");
        // an entry on A while paused: skipped, nothing placed
        int placed = a.placed();
        runnerOf("A").getEventBusForTest().publish(v7(P, P - 15, P + 60, clock.instant()));
        settle();
        assertThat(a.placed()).isEqualTo(placed);
        assertThat(gatesA).anyMatch(g -> g.getGate().equals("HEDGE") && g.getReason().contains("paused"));
        // the hand trade is gone and the operator acknowledged: entries resume
        others = List.of();
        fleet.interlock().acknowledge("test");
        reconcile();
        assertThat(fleet.interlock().isPaused()).isFalse();
        assertThat(fleet.interlock().check("A", "MNQ", Side.LONG).allowed()).isTrue();
        assertThat(kinds()).contains(HedgeEvent.Kind.ACK);
        assertThat(fleet.views().get(0).status().name()).isEqualTo("FLAT");
    }

    @Test
    @DisplayName("(c) a stale ledger blocks every entry and never an exit")
    void aStaleLedgerBlocksEntriesAndNeverExits() throws Exception {
        startLive(NY_AM);
        openLongOnA(NY_AM);
        assertThat(fleet.interlock().status().stale()).isFalse();
        clock.now = clock.now.plusSeconds(150);   // no reconcile for 2 x 30 s + a bit
        assertThat(fleet.interlock().status().stale()).isTrue();
        HedgeInterlock.Decision d = fleet.interlock().check("B", "MNQ", Side.LONG);
        assertThat(d.allowed()).isFalse();
        assertThat(d.kind()).isEqualTo(HedgeEvent.Kind.STALE);
        // TSS on B: the Asia leg at 20:05 is skipped by the gate while the ledger is stale
        int placed = a.placed();
        runnerOf("A").getEventBusForTest().publish(v7(P, P - 15, P + 60, clock.instant()));
        settle();
        assertThat(a.placed()).as("no second entry on A").isEqualTo(placed);
        assertThat(gatesA).anyMatch(g -> g.getGate().equals("HEDGE") && g.getReason().contains("ledger stale"));
        // the exit goes through: the dashboard's Flatten on account A
        int market = a.marketOrders();
        fleet.flatten("A", "test");
        settle();
        assertThat(a.marketOrders()).isEqualTo(market + 1);
        assertThat(a.position).isZero();
        assertThat(a.book).isEmpty();
        assertThat(fleet.registry().changes(1).get(0).field()).isEqualTo("flatten");
    }

    @Test
    @DisplayName("(d) a strategy change on a non-flat account is refused (409); once flat it is applied at the next tick with a fresh state file")
    void aStrategyChangeWaitsForAFlatAccount() throws Exception {
        startLive(NY_AM);
        openLongOnA(NY_AM);
        AccountRegistry.Patch toTss = new AccountRegistry.Patch(StrategyKind.TSS, null, null, null, null, null);
        assertThatThrownBy(() -> fleet.patch("A", toTss, "test")).isInstanceOf(AccountRegistry.NotFlatException.class)
                .hasMessageContaining("must be flat").hasMessageContaining("LONG 5 MNQ open");
        assertThat(fleet.view("A").strategy()).isEqualTo(StrategyKind.MM);
        // path and pause never need a flat account
        fleet.patch("A", new AccountRegistry.Patch(null, null, null, null, null, true), "test");
        runner.applyAssignments(this::connectorFor);
        assertThat(runnerOf("A").isPaused()).isTrue();
        fleet.patch("A", new AccountRegistry.Patch(null, null, null, null, null, false), "test");
        runner.applyAssignments(this::connectorFor);
        assertThat(runnerOf("A").isPaused()).isFalse();

        fleet.flatten("A", "switch");
        settle();
        assertThat(a.position).isZero();
        LiveEngineRunner before = runnerOf("A");
        fleet.patch("A", toTss, "test");
        assertThat(fleet.view("A").strategy()).isEqualTo(StrategyKind.TSS);
        assertThat(runnerOf("A")).as("not before the tick").isSameAs(before);
        runner.applyAssignments(this::connectorFor);
        LiveEngineRunner after = runnerOf("A");
        assertThat(after).isNotSameAs(before);
        assertThat(after.fleetAccount().strategy()).isEqualTo(StrategyKind.TSS);
        assertThat(after.isRunning()).isTrue();
        assertThat(before.isRunning()).isFalse();
        assertThat(after.fleetMode()).isEqualTo("SHADOW");
        assertThat(fleet.feed("A")).isNotNull();
        assertThat(fleet.view("A").mode()).isEqualTo("SHADOW");
        assertThat(text()).contains("account A: strategy MM -> TSS (flat, applied now)", "account A runs TSS only");
        // the old runner's state is set aside, the new strategy starts at $0
        assertThat(Files.exists(dir.resolve("combined.A.state"))).as("MM's own file is left alone").isTrue();
        assertThat(fleet.view("A").phaseProfit()).isZero();
        // and back to MM: the phase starts at $0 (the earlier combined.A.state is set aside as .bak)
        fleet.patch("A", new AccountRegistry.Patch(StrategyKind.MM, null, null, null, null, null), "test");
        runner.applyAssignments(this::connectorFor);
        assertThat(runnerOf("A").fleetAccount().strategy()).isEqualTo(StrategyKind.MM);
        try (var files = Files.list(dir)) {
            assertThat(files.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("combined.A.state.") && n.endsWith(".bak")).count()).isEqualTo(1);
        }
        assertThat(fleet.registry().changes(10)).extracting(c -> c.field()).contains("strategy", "paused", "flatten");
    }

    @Test
    @DisplayName("(e) without accounts.keys the single-account runner is as before: combined.state, no fleet account, not a fleet")
    void singleAccountConfigIsUntouched() throws Exception {
        saved.forEach((k, v) -> { if (k.startsWith("accounts.")) System.clearProperty(k); });
        set("live.strategy", "COMBINED");
        EngineConfig.reset();
        AccountAccess.resetForTests();
        clock.now = NY_AM;
        Fleet single = Fleet.create(EngineConfig.current(), () -> "", dir, clock);
        assertThat(single.registry().isConfiguredByKeys()).isFalse();
        assertThat(single.registry().isMultiAccount()).isFalse();
        LiveEngineRunner legacy = new LiveEngineRunner(50_000, ScalpConfig.activeRiskLimits(), a, clock, dir.resolve("orders.txt"));
        assertThat(legacy.fleetAccount()).isNull();
        assertThat(legacy.getCombinedLimits().tracker().path()).isEqualTo(dir.resolve("combined.state"));
        assertThat(Files.exists(dir.resolve("combined.A.state"))).isFalse();
        assertThat(text()).doesNotContain("[FLEET]", "runs TSS only");
    }
}
