package com.topstep.trading.fleet;

import com.topstep.trading.event.EngineTelemetry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** V8 spec section 3 and invariants 1 and 2, on a scripted ledger: no engine, no broker. */
@DisplayName("HedgeInterlock (V8 spec section 3)")
class HedgeInterlockTest {

    private static final String ID_A = "1001", ID_B = "1002", ID_MANUAL = "1003";
    /** 14:00 ET on a Tuesday: inside MM's 10:00-15:30 window. */
    private static final Instant NOON = Instant.parse("2026-12-29T19:00:00Z");

    private final HedgeInterlock.Settings settings = new HedgeInterlock.Settings(HedgeInterlock.Settings.parseGroups("MNQ,NQ;MES,ES"), 30, true);
    private final FleetLedger ledger = new FleetLedger();
    private final List<String> flattened = new ArrayList<>();
    private HedgeInterlock lock;

    @BeforeEach
    void setUp() {
        EngineTelemetry.resetForTests();
        ledger.setManaged(Map.of(ID_A, "A", ID_B, "B"));
        lock = new HedgeInterlock(settings, ledger, HedgeInterlock.AccountLookup.of(Map.of("A", ID_A, "B", ID_B), StrategyKind.MM),
                Clock.fixed(NOON, ZoneOffset.UTC));
        lock.setFlattener((id, why) -> flattened.add(id + ": " + why));
    }

    @AfterEach
    void tearDown() {
        EngineTelemetry.resetForTests();
    }

    private static FleetLedger.AccountSnapshot account(String id, FleetLedger.LedgerPosition... positions) {
        return new FleetLedger.AccountSnapshot(id, "acct-" + id, false, List.of(positions), List.of(), NOON, FleetLedger.Source.API);
    }

    private static FleetLedger.LedgerPosition pos(String root, Side side, int qty) {
        return new FleetLedger.LedgerPosition(root, side, qty, 20_000, NOON);
    }

    private void reconcileFlat() {
        lock.reconcile(List.of(account(ID_A), account(ID_B)), NOON);
    }

    @Test
    @DisplayName("invariant 2: before the first reconcile and after 2 x reconcileSeconds every entry is blocked as STALE")
    void staleLedgerBlocks() {
        HedgeInterlock.Decision d = lock.check("A", "MNQ", Side.LONG, NOON);
        assertThat(d.allowed()).isFalse();
        assertThat(d.kind()).isEqualTo(HedgeEvent.Kind.STALE);
        assertThat(d.reason()).contains("ledger stale", "never reconciled");
        assertThat(lock.allow("A", "MNQ", Side.LONG)).isFalse();

        reconcileFlat();
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON.plusSeconds(60)).allowed()).as("60 s = the limit, still fresh").isTrue();
        HedgeInterlock.Decision stale = lock.check("A", "MNQ", Side.LONG, NOON.plusSeconds(61));
        assertThat(stale.allowed()).isFalse();
        assertThat(stale.kind()).isEqualTo(HedgeEvent.Kind.STALE);
        assertThat(stale.reason()).contains("61 s ago, limit 60 s");

        HedgeInterlock.Status s = lock.status(NOON.plusSeconds(61));
        assertThat(s.stale()).isTrue();
        assertThat(s.ledgerAgeSeconds()).isEqualTo(61);
        assertThat(s.blocksToday()).isEqualTo(3);
        assertThat(s.lastEvent().kind()).isEqualTo(HedgeEvent.Kind.STALE);
        assertThat(EngineTelemetry.gateCounts()).containsEntry("STALE", 3L);
    }

    @Test
    @DisplayName("invariant 1: an opposite position in the group on another account blocks; the same side is allowed and logged")
    void oppositePositionBlocks() {
        lock.reconcile(List.of(account(ID_A), account(ID_B, pos("MNQ", Side.SHORT, 20))), NOON);
        HedgeInterlock.Decision d = lock.check("A", "NQ", Side.LONG, NOON);
        assertThat(d.allowed()).isFalse();
        assertThat(d.kind()).isEqualTo(HedgeEvent.Kind.HEDGE_BLOCK);
        assertThat(d.otherAccount()).isEqualTo("B");
        assertThat(d.reason()).isEqualTo("would hedge against B (SHORT 20 MNQ)");
        // the same side is not a hedge
        HedgeInterlock.Decision same = lock.check("A", "MNQ", Side.SHORT, NOON);
        assertThat(same.allowed()).isTrue();
        assertThat(same.kind()).isEqualTo(HedgeEvent.Kind.SAME_SIDE);
        // another group is free
        assertThat(lock.check("A", "MES", Side.LONG, NOON).allowed()).isTrue();
        assertThat(lock.check("A", "MGC", Side.LONG, NOON).allowed()).isTrue();
        // B asking about its own position is not blocked by itself
        assertThat(lock.check("B", "MNQ", Side.LONG, NOON).allowed()).as("B reverses itself: not a hedge across accounts").isTrue();
        List<HedgeEvent> events = lock.events(10);
        assertThat(events.get(events.size() - 1).kind()).isEqualTo(HedgeEvent.Kind.HEDGE_BLOCK);
        assertThat(events).extracting(HedgeEvent::kind).contains(HedgeEvent.Kind.SAME_SIDE);
        assertThat(EngineTelemetry.gateCounts()).containsEntry("HEDGE_BLOCK", 1L).containsEntry("SAME_SIDE", 1L);
    }

    @Test
    @DisplayName("an opposing ENTRY order working on another account blocks too; its stop/target do not count")
    void opposingWorkingEntryBlocks() {
        FleetLedger.AccountSnapshot b = new FleetLedger.AccountSnapshot(ID_B, "B", false, List.of(),
                List.of(new FleetLedger.LedgerOrder("77", "MNQ", Side.SHORT, 20, NOON)), NOON, FleetLedger.Source.API);
        lock.reconcile(List.of(account(ID_A), b), NOON);
        HedgeInterlock.Decision d = lock.check("A", "MNQ", Side.LONG, NOON);
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).isEqualTo("opposing entry working on B (SHORT 20 MNQ)");
        assertThat(lock.check("A", "MNQ", Side.SHORT, NOON).allowed()).isTrue();
    }

    @Test
    @DisplayName("an account the engine does not run (manual trade) counts for the block, shown by its name")
    void unmanagedAccountCounts() {
        lock.reconcile(List.of(account(ID_A), account(ID_B), account(ID_MANUAL, pos("ES", Side.LONG, 1))), NOON);
        HedgeInterlock.Decision d = lock.check("B", "MES", Side.SHORT, NOON);
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).isEqualTo("would hedge against acct-1003 (LONG 1 ES)");
    }

    @Test
    @DisplayName("spec 3.3: a detected hedge flattens the managed side(s), pauses every entry until acknowledged, and exits are never blocked")
    void detectedHedgeFlattensAndPauses() {
        lock.reconcile(List.of(account(ID_A, pos("MNQ", Side.LONG, 5)), account(ID_B), account(ID_MANUAL, pos("NQ", Side.SHORT, 1))), NOON);
        assertThat(lock.isDetected()).isTrue();
        assertThat(lock.isPaused()).isTrue();
        assertThat(flattened).as("only the engine-managed position is flattened").containsExactly("1001: hedge against acct-1003 in MNQ");
        List<HedgeEvent> events = lock.events(10);
        assertThat(events).extracting(HedgeEvent::kind).containsExactly(HedgeEvent.Kind.AUTO_FLATTEN, HedgeEvent.Kind.HEDGE_DETECTED);
        assertThat(events.get(1).text()).contains("A holds LONG 5 MNQ", "acct-1003 holds SHORT 1 NQ");
        assertThat(EngineTelemetry.errorCounts()).containsKey("HedgeInterlock");

        // every account is paused, even in another group
        HedgeInterlock.Decision d = lock.check("B", "MES", Side.LONG, NOON);
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).contains("paused");
        // the same hedge is not reported twice
        lock.reconcile(List.of(account(ID_A, pos("MNQ", Side.LONG, 5)), account(ID_B), account(ID_MANUAL, pos("NQ", Side.SHORT, 1))), NOON.plusSeconds(30));
        assertThat(flattened).hasSize(1);
        HedgeInterlock.Status s = lock.status(NOON.plusSeconds(30));
        assertThat(s.detected()).isTrue();
        assertThat(s.pausedForHedge()).isTrue();
        assertThat(s.positions()).hasSize(2);
        assertThat(s.positions().get(0).managed()).isTrue();
        assertThat(s.positions().get(1).managed()).isFalse();

        lock.acknowledge("bryan");
        assertThat(lock.isPaused()).isFalse();
        assertThat(lock.events(1).get(0).kind()).isEqualTo(HedgeEvent.Kind.ACK);
        lock.reconcile(List.of(account(ID_A), account(ID_B), account(ID_MANUAL)), NOON.plusSeconds(60));
        assertThat(lock.check("B", "MES", Side.LONG, NOON.plusSeconds(60)).allowed()).isTrue();

        // a hedge that comes back after the acknowledge is a new alert
        lock.reconcile(List.of(account(ID_A, pos("MNQ", Side.LONG, 5)), account(ID_B), account(ID_MANUAL, pos("NQ", Side.SHORT, 1))), NOON.plusSeconds(90));
        assertThat(flattened).hasSize(2);
        assertThat(lock.isPaused()).isTrue();
    }

    @Test
    @DisplayName("hedge.autoFlatten=false: alert and pause only")
    void noAutoFlatten() {
        HedgeInterlock quiet = new HedgeInterlock(new HedgeInterlock.Settings(settings.groups(), 30, false), ledger,
                HedgeInterlock.AccountLookup.of(Map.of("A", ID_A, "B", ID_B), StrategyKind.MM), Clock.fixed(NOON, ZoneOffset.UTC));
        quiet.setFlattener((id, why) -> flattened.add(id));
        quiet.reconcile(List.of(account(ID_A, pos("MNQ", Side.LONG, 5)), account(ID_B, pos("MNQ", Side.SHORT, 20))), NOON);
        assertThat(flattened).isEmpty();
        assertThat(quiet.isPaused()).isTrue();
        assertThat(quiet.events(5)).extracting(HedgeEvent::kind).containsExactly(HedgeEvent.Kind.HEDGE_DETECTED);
    }

    @Test
    @DisplayName("a stale ledger blocks entries only: the reconcile that detects a hedge still flattens")
    void staleDoesNotStopExits() {
        // nothing reconciled for an hour, then the first reconcile shows a hedge
        lock.reconcile(List.of(account(ID_A, pos("MNQ", Side.LONG, 5)), account(ID_B, pos("MNQ", Side.SHORT, 20))), NOON.plusSeconds(3600));
        assertThat(flattened).hasSize(2);
    }

    @Test
    @DisplayName("spec 3.4: outside the strategy's operating window the entry is refused")
    void operatingWindow() {
        reconcileFlat();
        lock.setWindow(StrategyKind.MM, OperatingWindows.parse("hedge.window.MM", "10:00-15:30"));
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON).allowed()).as("14:00 ET").isTrue();
        Instant evening = Instant.parse("2026-12-30T01:00:00Z");   // 20:00 ET
        lock.reconcile(List.of(account(ID_A), account(ID_B)), evening);
        HedgeInterlock.Decision d = lock.check("A", "MNQ", Side.LONG, evening);
        assertThat(d.allowed()).isFalse();
        assertThat(d.reason()).isEqualTo("outside the MM operating window 10:00-15:30 ET");
        lock.setWindow(StrategyKind.MM, OperatingWindows.ANY);
        assertThat(lock.check("A", "MNQ", Side.LONG, evening).allowed()).isTrue();

        OperatingWindows asia = OperatingWindows.parse("x", "20:00-20:45,03:00-03:45");
        assertThat(asia.contains(evening)).isTrue();
        assertThat(asia.contains(NOON)).isFalse();
        OperatingWindows.Window wrap = new OperatingWindows.Window(LocalTime.of(23, 30), LocalTime.of(0, 30));
        assertThat(wrap.contains(LocalTime.of(23, 59))).isTrue();
        assertThat(wrap.contains(LocalTime.of(0, 29))).isTrue();
        assertThat(wrap.contains(LocalTime.of(0, 30))).isFalse();
    }

    @Test
    @DisplayName("groups and roots: MNQ/NQ and MES/ES correlate; contract ids and month codes map to the root")
    void groupsAndRoots() {
        assertThat(settings.groupOf("NQ")).isEqualTo(Set.of("MNQ", "NQ"));
        assertThat(settings.groupOf("CON.F.US.MES.H27")).isEqualTo(Set.of("MES", "ES"));
        assertThat(settings.groupOf("MGC")).isEqualTo(Set.of("MGC"));
        assertThat(settings.staleAfterSeconds()).isEqualTo(60);
        assertThat(settings.describeGroups()).isEqualTo("MNQ,NQ;ES,MES");
        assertThat(FleetLedger.normalizeRoot("MNQZ6")).isEqualTo("MNQ");
        assertThat(FleetLedger.normalizeRoot("MNQZ26")).isEqualTo("MNQ");
        assertThat(FleetLedger.normalizeRoot("mnq")).isEqualTo("MNQ");
        assertThat(FleetLedger.normalizeRoot("CON.F.US.ENQ.Z26")).isEqualTo("NQ");
        assertThat(FleetLedger.normalizeRoot("CON.F.US.EP.H27")).isEqualTo("ES");
        assertThat(FleetLedger.normalizeRoot("ES.H7")).isEqualTo("ES");
        assertThat(FleetLedger.normalizeRoot("M2K")).isEqualTo("M2K");
    }

    @Test
    @DisplayName("the ledger follows the engine's own fills between reconciles, and a reconcile replaces every row")
    void ledgerFills() {
        reconcileFlat();
        ledger.position(ID_B, "MNQ", Side.SHORT, 20, 20_100, NOON);
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON).allowed()).isFalse();
        ledger.flat(ID_B, "MNQ", NOON);
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON).allowed()).isTrue();
        ledger.workingEntry(ID_B, "9", "MNQ", Side.SHORT, 20, NOON);
        assertThat(ledger.notFlatReason(ID_B)).isEqualTo("entry SHORT 20 MNQ working");
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON).allowed()).isFalse();
        ledger.entryDone(ID_B, "9", NOON);
        assertThat(ledger.notFlatReason(ID_B)).isNull();
        assertThat(lock.check("A", "MNQ", Side.LONG, NOON).allowed()).isTrue();
        ledger.position(ID_B, "MNQ", Side.SHORT, 20, 20_100, NOON);
        lock.reconcile(List.of(account(ID_A), account(ID_B)), NOON);
        assertThat(ledger.snapshot(ID_B).isFlat()).as("the API view wins").isTrue();
        assertThat(ledger.snapshot(ID_B).source()).isEqualTo(FleetLedger.Source.API);
    }
}
