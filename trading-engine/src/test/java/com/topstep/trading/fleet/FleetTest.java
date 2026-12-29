package com.topstep.trading.fleet;

import com.topstep.trading.config.EngineConfig;
import com.topstep.trading.config.EngineConfigLoader;
import com.topstep.trading.risk.PhaseTracker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** V8: the Fleet wires registry, ledger, interlock and payout trackers, and builds the AccountViews of the API. */
@DisplayName("Fleet (V8 wiring object)")
class FleetTest {

    @TempDir Path dir;
    /** 14:00 ET, Tuesday. */
    private static final Instant NOW = Instant.parse("2026-12-29T19:00:00Z");
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    @BeforeEach
    @AfterEach
    void clean() {
        EngineConfig.reset();
        AccountAccess.resetForTests();
    }

    private static EngineConfig config(String... kv) {
        Map<String, String> sys = new HashMap<>();
        sys.put("engine.props", "NONE");
        for (int i = 0; i < kv.length; i += 2) sys.put(kv[i], kv[i + 1]);
        EngineConfig c = EngineConfigLoader.load(Map.of(), sys::get);
        EngineConfig.install(c);
        return c;
    }

    private Fleet twoAccounts() {
        return Fleet.create(config("accounts.keys", "A,B",
                "accounts.A.id", "PRAC-TEST-A", "accounts.A.strategy", "MM",
                "accounts.B.id", "PRAC-TEST-B", "accounts.B.strategy", "TSS", "accounts.B.path", "CONSISTENCY"), () -> "", dir, clock);
    }

    @Test
    @DisplayName("single-account fallback: one view, FLAT, with the spec's fields; the interlock is stale until a reconcile")
    void singleAccountViews() {
        Fleet f = Fleet.create(config("live.strategy", "COMBINED"), () -> "PRAC-FALLBACK", dir, clock);
        List<AccountView> views = f.views();
        assertThat(views).hasSize(1);
        AccountView a = views.get(0);
        assertThat(a.key()).isEqualTo("A");
        assertThat(a.strategy()).isEqualTo(StrategyKind.MM);
        assertThat(a.status()).isEqualTo(AccountView.Status.FLAT);
        assertThat(a.mode()).isEqualTo("LIVE");
        Map<String, Object> api = a.toApiMap();
        assertThat(api).containsKeys("key", "id", "displayName", "strategy", "mode", "phase", "path", "accountClass", "enabled", "paused", "balance",
                "phaseProfit", "todayPnl", "openPnl", "mllFloor", "roomToMll", "dayLossRoom", "dayWinRoom", "position", "workingOrders", "status",
                "payout", "lastDecision", "computedAt");
        assertThat(api.get("dayLossRoom")).as("no tracker bound yet").isNull();
        assertThat(api.get("balance")).isEqualTo(50_000.0);
        assertThat(f.interlock().status().stale()).isTrue();
        assertThat(f.gate().allow("A", "MNQ", Side.LONG)).isFalse();
        assertThat(f.interlock().windowOf(StrategyKind.MM).toString()).isEqualTo("10:00-15:30 ET");
        assertThat(f.interlock().windowOf(StrategyKind.TSS).toString()).as("London close stays off while MM runs").isEqualTo("20:00-20:45,03:00-03:45 ET");
    }

    @Test
    @DisplayName("a bound feed fills the view: balance, position, tracker rooms, status; a non-flat account refuses a strategy change")
    void boundFeed() {
        Fleet f = twoAccounts();
        PhaseTracker tracker = new PhaseTracker("COMBINED", "accounts.A.phase", new PhaseTracker.Limits(PhaseTracker.Phase.EVAL, 1550, 1000, 3000),
                dir.resolve("combined.A.state"), d -> { });
        tracker.booked(250, NOW);
        AccountView.PositionView[] position = {new AccountView.PositionView("MNQ", Side.LONG, 5, 20_000, NOW)};
        List<String> flattens = new ArrayList<>();
        f.bind("A", new AccountFeed() {
            @Override public double balance() { return 50_250; }
            @Override public double openPnl() { return 40; }
            @Override public PhaseTracker phaseTracker() { return tracker; }
            @Override public AccountView.PositionView position() { return position[0]; }
            @Override public int workingOrders() { return 2; }
            @Override public void flatten(String reason) { flattens.add(reason); position[0] = null; }
        });
        AccountView a = f.view("A");
        assertThat(a.balance()).isEqualTo(50_250);
        assertThat(a.phaseProfit()).isEqualTo(250);
        assertThat(a.todayPnl()).isEqualTo(250);
        assertThat(a.openPnl()).isEqualTo(40);
        assertThat(a.dayLossRoom()).isEqualTo(1250);
        assertThat(a.dayWinRoom()).isEqualTo(1300);
        assertThat(a.position().qty()).isEqualTo(5);
        assertThat(a.workingOrders()).isEqualTo(2);
        assertThat(a.status()).isEqualTo(AccountView.Status.TRADING);
        assertThat(a.toApiMap().get("position")).isInstanceOf(Map.class);

        assertThatThrownBy(() -> f.patch("A", new AccountRegistry.Patch(StrategyKind.TSS, null, null, null, null, null), "dashboard"))
                .isInstanceOf(AccountRegistry.NotFlatException.class).hasMessageContaining("LONG 5 MNQ open");
        assertThat(f.patch("A", new AccountRegistry.Patch(null, null, null, null, null, true), "dashboard").status()).isEqualTo(AccountView.Status.PAUSED);

        f.flatten("A", "operator");
        assertThat(flattens).containsExactly("operator");
        assertThat(f.registry().changes(1).get(0).field()).isEqualTo("flatten");
        f.patch("A", new AccountRegistry.Patch(null, null, null, null, null, false), "dashboard");
        assertThat(f.view("A").status()).as("flat now, position gone").isEqualTo(AccountView.Status.FLAT);
        // B has no feed: flatten says so (409 in the API)
        assertThatThrownBy(() -> f.flatten("B", "x")).isInstanceOf(IllegalStateException.class).hasMessageContaining("not running");
        assertThat(f.view("B").mode()).as("TSS default mode").isEqualTo("SHADOW");
        assertThat(f.view("B").payout().path()).isEqualTo(PayoutPath.CONSISTENCY);
        // day ended by the tracker shows as DAY_ENDED_LOSS
        tracker.check(NOW, 0, -1250);
        assertThat(f.view("A").status()).isEqualTo(AccountView.Status.DAY_ENDED_LOSS);
    }

    @Test
    @DisplayName("the ledger's own view of an account makes it non-flat too (a manual trade on an engine account)")
    void ledgerBlocksChange() {
        Fleet f = twoAccounts();
        f.ledger().position("PRAC-TEST-B", "MNQ", Side.SHORT, 20, 20_000, NOW);
        assertThatThrownBy(() -> f.patch("B", new AccountRegistry.Patch(StrategyKind.NONE, null, null, null, null, null), "dashboard"))
                .isInstanceOf(AccountRegistry.NotFlatException.class).hasMessageContaining("SHORT 20 MNQ open");
        assertThat(f.view("B").position().side()).isEqualTo(Side.SHORT);
        assertThat(f.view("B").status()).isEqualTo(AccountView.Status.TRADING);
    }

    @Test
    @DisplayName("API snapshots keyed by numeric id are filed under the configured id when the name matches")
    void rekeysApiSnapshots() {
        Fleet f = twoAccounts();
        List<FleetLedger.AccountSnapshot> api = List.of(
                new FleetLedger.AccountSnapshot("28042793", "PRAC-TEST-A", false, List.of(), List.of(), NOW, FleetLedger.Source.API),
                new FleetLedger.AccountSnapshot("28042794", "PRAC-TEST-B", false, List.of(new FleetLedger.LedgerPosition("MNQ", Side.SHORT, 20, 1, NOW)), List.of(), NOW, FleetLedger.Source.API),
                new FleetLedger.AccountSnapshot("28042795", "50KTC-MANUAL", false, List.of(), List.of(), NOW, FleetLedger.Source.API));
        f.reconcileOnce(() -> api);
        assertThat(f.ledger().snapshot("PRAC-TEST-B")).isNotNull();
        assertThat(f.ledger().snapshot("28042795")).isNotNull();
        assertThat(f.ledger().isManaged("PRAC-TEST-B")).isTrue();
        assertThat(f.ledger().isManaged("28042795")).isFalse();
        HedgeInterlock.Decision d = f.interlock().check("A", "MNQ", Side.LONG, NOW);
        assertThat(d.allowed()).isFalse();
        assertThat(d.otherAccount()).isEqualTo("B");
        assertThat(f.interlock().status(NOW).positions().get(0).account()).isEqualTo("B");
        // a failing source leaves the ledger as it is (and it goes stale by itself)
        f.reconcileOnce(() -> { throw new IllegalStateException("API down"); });
        assertThat(f.ledger().lastReconcile()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("payout taken through the fleet resets the tracker and is logged")
    void payoutTaken() {
        Fleet f = twoAccounts();
        PayoutTracker.Snapshot s = f.payoutTaken("B", 1200, "dashboard");
        assertThat(s.lastPayoutAmount()).isEqualTo(1200);
        assertThat(s.mllLocked()).isTrue();
        assertThat(f.registry().changes(1).get(0)).satisfies(c -> {
            assertThat(c.field()).isEqualTo("payoutTaken");
            assertThat(c.after()).isEqualTo("1200.00");
        });
        assertThat(f.payout("B").stateFile()).isEqualTo(dir.resolve("payout.B.state"));
    }
}
