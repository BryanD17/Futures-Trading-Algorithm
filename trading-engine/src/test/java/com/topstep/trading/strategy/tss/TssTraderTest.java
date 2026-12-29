package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
import com.topstep.trading.strategy.LiveStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The TSS driver on a fake engine. Monday 2026-10-05 (EDT): the Asia open is Sunday 20:00 ET = 2026-10-05T00:00Z, the London
 * open 07:00Z. Window open 30000 unless a test says otherwise; 20 MNQ, target 12.5 points, stop 41.75.
 */
class TssTraderTest {

    static final Instant ASIA = Instant.parse("2026-10-05T00:00:00Z");
    static final Instant LONDON = Instant.parse("2026-10-05T07:00:00Z");
    static final double P = 30000;

    /** A scripted engine: what it holds is set by the test, what it is told is recorded. */
    static final class FakeEngine implements TssTrader.Engine {
        Instant now = ASIA;
        boolean live = true;
        int position;
        boolean resting;
        String busy;
        double entryPrice = Double.NaN;
        double realized;
        final List<StrategySignalEvent> signals = new ArrayList<>();
        final List<String> cancels = new ArrayList<>();
        final List<String> closes = new ArrayList<>();
        final List<GateDecisionEvent> telemetry = new ArrayList<>();

        @Override public Instant now() { return now; }
        @Override public boolean isLive(Instant candleTime) { return live; }
        @Override public int position() { return position; }
        @Override public boolean entryResting() { return resting; }
        @Override public String busy() { return busy; }
        @Override public double entryPrice() { return entryPrice; }
        @Override public double realizedPnl() { return realized; }
        @Override public void enter(StrategySignalEvent signal) { signals.add(signal); }
        @Override public void cancelEntry(String why, Instant candleTime) { cancels.add(why); resting = false; }
        @Override public void close(String why) { closes.add(why); }
        @Override public void telemetry(GateDecisionEvent event) { telemetry.add(event); }

        List<String> gates() { return telemetry.stream().map(GateDecisionEvent::getGate).toList(); }
    }

    @TempDir Path dir;
    final FakeEngine engine = new FakeEngine();
    boolean allow = true;
    private final PrintStream console = System.out;
    private final ByteArrayOutputStream log = new ByteArrayOutputStream();

    @BeforeEach void quiet() { System.setOut(new PrintStream(log, true, StandardCharsets.UTF_8)); }

    @AfterEach void loud() { System.setOut(console); }

    String text() { return log.toString(StandardCharsets.UTF_8); }

    static TssConfig config(List<TssWindow> windows, TssDirection rule, double cap, int losses, int hold, TssConfig.Mode mode) {
        return new TssConfig(windows, 3, rule, 20, 500, 1667, cap, losses, hold, 0, mode);
    }

    TssTrader trader(TssConfig c) {
        return new TssTrader(engine, c, "A", dir, (k, root, side) -> allow, new TssPhaseState(TssPhaseState.Phase.EVAL));
    }

    TssTrader trader() { return trader(TssConfig.defaults()); }

    /** One 1m candle {@code minute} minutes after {@code base}; the clock stands one minute later. */
    Candle feed(TssTrader t, Instant base, int minute, double open, double high, double low, double close) {
        Candle c = new Candle("MNQ", base.plusSeconds(60L * minute), open, high, low, close, 10);
        engine.now = c.getTimestamp().plusSeconds(61);
        t.onCandle(c);
        return c;
    }

    void flat(TssTrader t, Instant base, int from, int to, double price) {
        for (int m = from; m < to; m++) feed(t, base, m, price, price, price, price);
    }

    /** The first 5 minutes of the leg at {@code base} close at {@code close}: a decision at the fifth. */
    void signal(TssTrader t, Instant base, double close) {
        flat(t, base, 0, 4, P);
        feed(t, base, 4, P, Math.max(P, close), Math.min(P, close), close);
    }

    Map<String, String> state() throws Exception {
        Map<String, String> m = new java.util.TreeMap<>();
        for (String line : Files.readAllLines(dir.resolve("tss.A.state"))) m.put(line.substring(0, line.indexOf('=')), line.substring(line.indexOf('=') + 1));
        return m;
    }

    List<String> csv() throws Exception { return Files.readAllLines(dir.resolve("tss.A.trades.csv")); }

    // ── shadow trades ───────────────────────────────────────────────────

    @Test void aLongLegIsSimulatedAndBookedAndNoOrderIsSent() throws Exception {
        TssTrader t = trader();
        signal(t, ASIA, P + 10);
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY");
        assertThat(engine.telemetry.get(0).getReason()).startsWith("TSS A SHADOW: ASIA_OPEN leg 1 (20:00) close 30010.00 vs window open 30000.00 -> LONG 20 MNQ");
        feed(t, ASIA, 5, P + 10, P + 11, P + 9, P + 10);                 // fills at 30010.25
        assertThat(text()).contains("SHADOW ASIA_OPEN leg 1 (20:00) filled LONG 20 MNQ at 30010.25, stop 29968.50, target 30022.75");
        feed(t, ASIA, 6, P + 10, P + 23, P + 9, P + 20);                 // one tick through the target
        assertThat(text()).contains("SHADOW ASIA_OPEN leg 1 (20:00) TARGET 30010.25 -> 30022.75: +$500.00, day +$500.00 after 1 trade(s), 0 loss(es)");
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY", "SHADOW_EXIT");
        assertThat(engine.signals).isEmpty();
        assertThat(engine.closes).isEmpty();
        assertThat(engine.cancels).isEmpty();
        assertThat(state()).containsEntry("dayPnl", "500.0").containsEntry("trades", "1").containsEntry("losses", "0")
                .containsEntry("ended", "").containsEntry("exposed", "false").containsEntry("mode", "SHADOW")
                .containsEntry("phase.phaseProfit", "500.0");
        assertThat(csv()).hasSize(2);
        assertThat(csv().get(1)).startsWith("SHADOW,A,2026-10-05,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-10-05T00:05:00Z,30010.25,2026-10-05T00:07:00Z,30022.75,TARGET,500.00,500.00");
        assertThat(t.shadowTrades()).hasSize(1);
        assertThat(t.shadowTrades().get(0).getNotes()).contains("SHADOW");
        assertThat(t.shadowTrades().get(0).getConfluenceFactors()).contains("SHADOW", "TSS");
        assertThat(t.phase().phaseProfit()).isEqualTo(500);
    }

    @Test void aShortLegAndALegWithoutDirection() {
        TssTrader t = trader();
        signal(t, ASIA, P - 10);
        assertThat(text()).contains("-> SHORT 20 MNQ at the market");
        feed(t, ASIA, 5, P - 10, P - 9, P - 11, P - 10);
        assertThat(text()).contains("filled SHORT 20 MNQ at 29989.75, stop 30031.50, target 29977.25");
        feed(t, ASIA, 6, P - 10, P - 9, P - 23, P - 20);
        assertThat(text()).contains("TARGET 29989.75 -> 29977.25: +$500.00");
        // Leg 2 closes exactly at the window open: no direction.
        flat(t, ASIA, 15, 20, P);
        assertThat(text()).contains("ASIA_OPEN leg 2 (20:15) close 30000.00 vs window open 30000.00 -> no direction, no trade");
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY", "SHADOW_EXIT", "TSS_FLAT");
    }

    @Test void theDayEndsAtTheCapWithTheOpenTradeIncluded() throws Exception {
        TssTrader t = trader();
        for (int leg = 0; leg < 2; leg++) {
            int b = 15 * leg;
            flat(t, ASIA, b, b + 4, P);
            feed(t, ASIA, b + 4, P, P + 10, P, P + 10);
            feed(t, ASIA, b + 5, P + 10, P + 10, P + 10, P + 10);
            feed(t, ASIA, b + 6, P + 10, P + 23, P + 10, P + 20);
        }
        assertThat(state()).containsEntry("dayPnl", "1000.0").containsEntry("ended", "");
        flat(t, ASIA, 30, 34, P);
        feed(t, ASIA, 34, P, P + 10, P, P + 10);
        feed(t, ASIA, 35, P + 10, P + 10, P + 10, P + 10);                 // long at 30010.25
        // High exactly at the target: not through (no fill), but the open trade is worth +$500 at the high -> day cap.
        feed(t, ASIA, 36, P + 10, P + 22.75, P + 10, P + 15);
        assertThat(text()).contains("DAILY PROFIT STOP: the day was up +$1,500.00, limit $1,500.00: no more trades until 17:00 Chicago time",
                "SHADOW close: DAILY PROFIT STOP", "TIME 30010.25 -> 30014.75: +$180.00, day +$1,180.00 after 3 trade(s)");
        assertThat(state()).containsEntry("dayPnl", "1180.0").containsEntry("trades", "3");
        assertThat(state().get("ended")).startsWith("DAILY PROFIT STOP");
        assertThat(engine.gates()).contains("DAY_ENDED");
        // London: skipped, never deferred.
        signal(t, LONDON, P + 10);
        assertThat(engine.gates()).last().isEqualTo("TSS_SKIP_DAY_ENDED");
        assertThat(text()).contains("LONDON_OPEN leg 1 (03:00) SKIPPED (DAY_ENDED): close 30010.00 vs window open 30000.00 -> want LONG, but DAILY PROFIT STOP");
        assertThat(engine.signals).isEmpty();
    }

    @Test void oneLossEndsTheDay() throws Exception {
        TssTrader t = trader();
        signal(t, ASIA, P + 10);
        feed(t, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        feed(t, ASIA, 6, P + 10, P + 10, P - 40, P - 30);                 // through the stop at 29968.5
        assertThat(text()).contains("STOP 30010.25 -> 29968.25: -$1,680.00, day -$1,680.00 after 1 trade(s), 1 loss(es)",
                "STOP AFTER LOSSES: 1 losing trade(s) today, limit 1: no more trades until 17:00 Chicago time");
        assertThat(state()).containsEntry("losses", "1");
        assertThat(state().get("ended")).startsWith("STOP AFTER LOSSES");
        signal(t, ASIA.plusSeconds(15 * 60), P + 10);
        assertThat(text()).contains("ASIA_OPEN leg 2 (20:15) SKIPPED (DAY_ENDED)");
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY", "SHADOW_EXIT", "DAY_ENDED", "TSS_SKIP_DAY_ENDED");
    }

    @Test void twoLossesWhenConfiguredSo() throws Exception {
        TssTrader t = trader(config(List.of(TssWindow.ASIA_OPEN), TssDirection.WINDOW_TREND, 1500, 2, 0, TssConfig.Mode.SHADOW));
        for (int leg = 0; leg < 2; leg++) {
            int b = 15 * leg;
            flat(t, ASIA, b, b + 4, P);
            feed(t, ASIA, b + 4, P, P + 10, P, P + 10);
            feed(t, ASIA, b + 5, P + 10, P + 10, P + 10, P + 10);
            feed(t, ASIA, b + 6, P + 10, P + 10, P - 40, P - 30);
            assertThat(state().get("ended").isEmpty()).isEqualTo(leg == 0);
        }
        assertThat(text()).contains("STOP AFTER LOSSES: 2 losing trade(s) today, limit 2");
    }

    @Test void flatByTenPastFourAndNoDecisionAfterFour() {
        Instant pm = Instant.parse("2026-10-05T19:30:00Z");   // 15:30 EDT
        TssTrader t = trader(config(List.of(TssWindow.NY_PM_CLOSE), TssDirection.WINDOW_TREND, 0, 0, 0, TssConfig.Mode.SHADOW));
        signal(t, pm, P + 10);
        feed(t, pm, 5, P + 10, P + 10, P + 10, P + 10);
        flat(t, pm, 6, 39, P + 12);                                        // 15:36 .. 16:08: the trade sits
        assertThat(text()).doesNotContain("TIME 30010.25");
        assertThat(text()).contains("NY_PM_CLOSE leg 2 (15:45) SKIPPED (POSITION)");
        assertThat(text()).contains("NY_PM_CLOSE leg 3 (16:00) SKIPPED (TIME): close 30012.00 vs window open 30000.00: decided at 16:05, too close to the 16:10 flat");
        feed(t, pm, 39, P + 12, P + 12, P + 12, P + 12);                   // 16:09, closes at 16:10
        assertThat(text()).contains("SHADOW close: flat by 16:10 ET", "TIME 30010.25 -> 30011.75: +$60.00");
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY", "TSS_SKIP_POSITION", "TSS_SKIP_TIME", "SHADOW_EXIT");
    }

    @Test void theMaximumHoldClosesAtTheMarket() {
        TssTrader t = trader(config(List.of(TssWindow.ASIA_OPEN), TssDirection.WINDOW_TREND, 0, 0, 3, TssConfig.Mode.SHADOW));
        signal(t, ASIA, P + 10);
        feed(t, ASIA, 5, P + 10, P + 10, P + 10, P + 10);   // filled 20:05
        feed(t, ASIA, 6, P + 10, P + 10, P + 10, P + 10);
        assertThat(text()).doesNotContain("held 3 minutes");
        feed(t, ASIA, 7, P + 11, P + 11, P + 11, P + 11);   // closes at 20:08: 3 minutes
        assertThat(text()).contains("SHADOW close: held 3 minutes (tss.maxHoldMinutes)", "TIME 30010.25 -> 30010.75: +$20.00");
    }

    @Test void theEntryGateSkipsTheLegAndTellsTelemetry() {
        TssTrader t = trader();
        allow = false;
        signal(t, ASIA, P + 10);
        assertThat(engine.gates()).containsExactly("TSS_SKIP_GATE");
        assertThat(engine.telemetry.get(0).getReason()).contains("refused by the entry gate (hedge interlock)");
        feed(t, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        assertThat(text()).doesNotContain("filled");
        allow = true;
        signal(t, ASIA.plusSeconds(15 * 60), P + 10);
        assertThat(engine.gates()).containsExactly("TSS_SKIP_GATE", "SHADOW_ENTRY");
    }

    @Test void twoCandleRuleDecidesAtTheSecondClose() {
        TssTrader t = trader(config(List.of(TssWindow.ASIA_OPEN), TssDirection.TWO_CANDLE, 0, 0, 0, TssConfig.Mode.SHADOW));
        for (int m = 0; m < 5; m++) feed(t, ASIA, m, P + m, P + m + 1, P + m, P + m + 1);           // 20:00 candle: up
        assertThat(engine.gates()).isEmpty();
        for (int m = 5; m < 10; m++) feed(t, ASIA, m, P + m, P + m + 1, P + m, P + m + 1);          // 20:05 candle: up
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY");
        assertThat(text()).contains("ASIA_OPEN leg 1 (20:00) candles up / up -> LONG 20 MNQ");
        feed(t, ASIA, 10, P + 10, P + 10, P + 10, P + 10);
        assertThat(text()).contains("filled LONG 20 MNQ at 30010.25");
        // Leg 2: up, then down -> nothing.
        for (int m = 15; m < 20; m++) feed(t, ASIA, m, P + 1, P + 2, P + 1, P + 2);
        for (int m = 20; m < 25; m++) feed(t, ASIA, m, P + 2, P + 2, P + 1, P + 1);
        assertThat(text()).contains("ASIA_OPEN leg 2 (20:15) candles up / down -> no direction, no trade");
    }

    @Test void replayedCandlesBuildTheBarsButNeverTrade() {
        TssTrader t = trader();
        engine.live = false;
        flat(t, ASIA, 0, 4, P);                              // the window open comes from replayed candles
        assertThat(engine.gates()).isEmpty();
        engine.live = true;
        feed(t, ASIA, 4, P, P + 10, P, P + 10);
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY");
        assertThat(text()).contains("close 30010.00 vs window open 30000.00");
    }

    @Test void withoutTheWindowOpenTheLegIsSkipped() {
        TssTrader t = trader();
        flat(t, ASIA, 1, 4, P);                              // 20:00 itself never came
        feed(t, ASIA, 4, P, P + 10, P, P + 10);
        assertThat(engine.gates()).as("the candle may still come").isEmpty();
        feed(t, ASIA, 5, P, P + 10, P, P + 10);
        assertThat(engine.gates()).containsExactly("TSS_SKIP_NO_DATA");
        assertThat(text()).contains("ASIA_OPEN leg 1 (20:00) SKIPPED (NO_DATA): its first 5 minutes were not seen");
        // Leg 2 has its own open, but the window's is still unknown.
        signal(t, ASIA.plusSeconds(15 * 60), P + 10);
        assertThat(text()).contains("ASIA_OPEN leg 2 (20:15) SKIPPED (NO_DATA): the window's open at 20:00 was not seen (started late?)");
    }

    @Test void aMissingLastMinuteDecidesLateWithWhatItHas() {
        TssTrader t = trader();
        flat(t, ASIA, 0, 4, P);
        feed(t, ASIA, 5, P + 10, P + 10, P + 10, P + 10);     // 20:04 never came; 20:05 closes the candle with the 20:03 close (30000)
        assertThat(text()).contains("ASIA_OPEN leg 1 (20:00) close 30000.00 vs window open 30000.00 (the 20:04 minute is missing) -> no direction, no trade");
    }

    @Test void holidaysAndWeekendsHaveNoLegs() {
        TssTrader t = trader();
        Instant thanksgivingEve = Instant.parse("2026-11-26T01:00:00Z");   // Wed 20:00 EST, session Thursday 2026-11-26
        signal(t, thanksgivingEve, P + 10);
        assertThat(engine.gates()).isEmpty();
        assertThat(text()).contains("no trades on 2026-11-26: Thanksgiving");
        Instant fridayEvening = Instant.parse("2026-10-10T00:00:00Z");     // Fri 20:00 EDT, session Saturday
        signal(t, fridayEvening, P + 10);
        assertThat(engine.gates()).isEmpty();
        assertThat(text()).contains("no trades on 2026-10-10: SATURDAY");
    }

    // ── restarts ────────────────────────────────────────────────────────

    @Test void anEndedDayStaysEndedAcrossARestartAndThePhaseProfitSurvives() throws Exception {
        TssTrader first = trader();
        signal(first, ASIA, P + 10);
        feed(first, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        feed(first, ASIA, 6, P + 10, P + 23, P + 10, P + 20);                   // +500
        signal(first, ASIA.plusSeconds(15 * 60), P + 10);
        feed(first, ASIA, 20, P + 10, P + 10, P + 10, P + 10);
        feed(first, ASIA, 21, P + 10, P + 10, P - 40, P - 30);                  // -1680: day over
        first.onStop();
        assertThat(state().get("ended")).startsWith("STOP AFTER LOSSES");

        FakeEngine again = new FakeEngine();
        TssTrader second = new TssTrader(again, TssConfig.defaults(), "A", dir, TssEntryGate.ALLOW, new TssPhaseState(TssPhaseState.Phase.EVAL));
        assertThat(second.phase().phaseProfit()).isEqualTo(-1180);
        again.live = false;                                  // the engine replays the evening first
        second.onCandle(new Candle("MNQ", ASIA, P, P, P, P, 10));
        again.live = true;
        Instant leg3 = ASIA.plusSeconds(30 * 60);
        for (int m = 0; m < 5; m++) {
            Candle c = new Candle("MNQ", leg3.plusSeconds(60L * m), P, P + 10, P, P + 10, 10);
            again.now = c.getTimestamp().plusSeconds(61);
            second.onCandle(c);
        }
        assertThat(text()).contains("restarted during 2026-10-05: -$1,180.00 booked in 2 trade(s), 1 loss(es), the day HAS ENDED: STOP AFTER LOSSES");
        assertThat(again.gates()).containsExactly("TSS_SKIP_DAY_ENDED");
        assertThat(state()).containsEntry("dayPnl", "-1180.0").containsEntry("trades", "2");
    }

    @Test void aShadowTradeOpenAtTheStopEndsTheDayAfterTheRestart() throws Exception {
        TssTrader first = trader();
        signal(first, ASIA, P + 10);
        feed(first, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        assertThat(state()).containsEntry("exposed", "true").containsEntry("openLeg", "ASIA_OPEN leg 1 (20:00)");

        FakeEngine again = new FakeEngine();
        TssTrader second = new TssTrader(again, TssConfig.defaults(), "A", dir, TssEntryGate.ALLOW, new TssPhaseState(TssPhaseState.Phase.EVAL));
        Candle c = new Candle("MNQ", ASIA.plusSeconds(6 * 60), P + 10, P + 10, P + 10, P + 10, 10);
        again.now = c.getTimestamp().plusSeconds(61);
        second.onCandle(c);
        assertThat(text()).contains("WARNING: a shadow trade that was open when the engine stopped is gone now and its result is unknown");
        assertThat(state().get("ended")).startsWith("UNKNOWN RESULT");
        assertThat(state()).containsEntry("exposed", "false");
    }

    @Test void aDamagedStateFileIsKeptAsBadAndTheStartIsFresh() throws Exception {
        Files.writeString(dir.resolve("tss.A.state"), "mode=SHADOW\nday=2026-10-05\ndayPnl=lots\nphase.phase=EVAL\nphase.phaseProfit=1\nphase.finished=false\nphase.bestEarlier=0\nphase.dayPnl=0\n");
        TssTrader t = trader();
        assertThat(Files.exists(dir.resolve("tss.A.state.bad"))).isTrue();
        assertThat(Files.exists(dir.resolve("tss.A.state"))).isFalse();
        assertThat(t.phase().phaseProfit()).isZero();
        signal(t, ASIA, P + 10);
        assertThat(engine.gates()).containsExactly("SHADOW_ENTRY");
    }

    @Test void aChangeOfModeDropsTheSavedShadowResults() throws Exception {
        TssTrader shadow = trader();
        signal(shadow, ASIA, P + 10);
        feed(shadow, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        feed(shadow, ASIA, 6, P + 10, P + 23, P + 10, P + 20);
        assertThat(state()).containsEntry("phase.phaseProfit", "500.0");
        TssTrader live = trader(config(TssConfig.defaults().windows(), TssDirection.WINDOW_TREND, 1500, 1, 0, TssConfig.Mode.LIVE));
        assertThat(live.phase().phaseProfit()).isZero();
        assertThat(text()).contains("tss.mode changed from SHADOW to LIVE: the saved day and phase are dropped");
    }

    // ── LIVE mode ───────────────────────────────────────────────────────

    @Test void liveModeSendsOneSignalWithTheBracketAndBooksTheEngineResult() throws Exception {
        TssTrader t = trader(config(TssConfig.defaults().windows(), TssDirection.WINDOW_TREND, 1500, 1, 0, TssConfig.Mode.LIVE));
        signal(t, ASIA, P + 10);
        assertThat(engine.signals).hasSize(1);
        StrategySignalEvent s = engine.signals.get(0);
        assertThat(s.getStrategy()).isEqualTo(LiveStrategy.TSS);
        assertThat(s.getSide()).isEqualTo(OrderSide.BUY);
        assertThat(s.getQuantity()).isEqualTo(20);
        assertThat(s.getEntryPrice()).isEqualTo(P + 12);            // 8 ticks through the market
        assertThat(s.getStopPrice()).isEqualTo(P + 12 - 41.75);
        assertThat(s.getTargetPrice()).isEqualTo(P + 12 + 12.5);
        assertThat(s.getCandleTime()).isEqualTo(ASIA.plusSeconds(4 * 60));
        assertThat(engine.gates()).containsExactly("TSS_ENTRY");
        assertThat(state()).containsEntry("exposed", "true");
        // The broker fills; the engine shows the position from the next candle on.
        engine.position = 20;
        engine.entryPrice = P + 11;
        feed(t, ASIA, 5, P + 11, P + 11, P + 11, P + 11);
        assertThat(text()).contains("LIVE ASIA_OPEN leg 1 (20:00) filled: 20 MNQ at 30011.00");
        assertThat(state()).containsEntry("trades", "1");
        // Leg 2 while the trade is open: skipped.
        signal(t, ASIA.plusSeconds(15 * 60), P + 10);
        assertThat(engine.signals).hasSize(1);
        assertThat(text()).contains("ASIA_OPEN leg 2 (20:15) SKIPPED (POSITION): close 30010.00 vs window open 30000.00 -> want LONG, but a position is open");
        // The stop fills at the broker: the engine is flat and booked -$1,670.
        engine.position = 0;
        engine.realized = -1670;
        feed(t, ASIA, 20, P - 40, P - 40, P - 40, P - 40);
        assertThat(text()).contains("LIVE ASIA_OPEN leg 1 (20:00) LOSS 30011.00 -> 29969.25: -$1,670.00, day -$1,670.00 after 1 trade(s), 1 loss(es)",
                "STOP AFTER LOSSES: 1 losing trade(s) today, limit 1");
        assertThat(csv().get(1)).startsWith("LIVE,A,2026-10-05,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-10-05T00:05:00Z,30011.00,2026-10-05T00:21:00Z,29969.25,LOSS,-1670.00,-1670.00");
        assertThat(t.shadowTrades()).isEmpty();
        assertThat(engine.closes).isEmpty();
    }

    @Test void liveModeCancelsAnEntryThatDoesNotFillAndClosesAtTheCap() {
        TssTrader t = trader(config(TssConfig.defaults().windows(), TssDirection.WINDOW_TREND, 300, 0, 0, TssConfig.Mode.LIVE));
        signal(t, ASIA, P + 10);
        engine.resting = true;
        feed(t, ASIA, 5, P + 10, P + 10, P + 10, P + 10);
        assertThat(engine.cancels).isEmpty();
        feed(t, ASIA, 6, P + 10, P + 10, P + 10, P + 10);
        assertThat(engine.cancels).containsExactly("TSS: not filled after 2 candles");
        // Leg 2 fills, then the day cap closes it through the engine.
        signal(t, ASIA.plusSeconds(15 * 60), P + 10);
        assertThat(engine.signals).hasSize(2);
        engine.position = 20;
        engine.entryPrice = P + 11;
        feed(t, ASIA, 20, P + 11, P + 11, P + 11, P + 11);
        feed(t, ASIA, 21, P + 11, P + 19, P + 11, P + 18);     // +$320 at the high
        assertThat(engine.closes).containsExactly("TSS DAILY PROFIT STOP: the day was up +$320.00, limit $300.00");
        assertThat(text()).contains("DAILY PROFIT STOP");
    }

    @Test void liveModeTakesOverAPositionTheEngineHoldsAtTheStart() {
        TssTrader t = trader(config(TssConfig.defaults().windows(), TssDirection.WINDOW_TREND, 1500, 1, 0, TssConfig.Mode.LIVE));
        engine.position = 20;
        engine.entryPrice = P;
        feed(t, ASIA, 0, P, P, P, P);
        assertThat(text()).contains("the engine holds 20 MNQ at 30000.0: TSS takes it over (adopted at 20:00)");
        engine.position = 0;
        engine.realized = 500;
        feed(t, ASIA, 1, P, P, P, P);
        assertThat(text()).contains("LIVE adopted at 20:00 WIN 30000.00 -> 30012.50: +$500.00");
    }

    @Test void theClockClosesALiveTradeWhenTheFeedDies() {
        TssTrader t = trader(config(TssConfig.defaults().windows(), TssDirection.WINDOW_TREND, 1500, 1, 0, TssConfig.Mode.LIVE));
        feed(t, ASIA, 0, P, P, P, P);
        engine.position = 20;
        engine.now = ASIA.plusSeconds(9 * 60);
        t.tick();
        assertThat(engine.closes).isEmpty();
        engine.now = ASIA.plusSeconds(11 * 60 + 1);
        t.tick();
        assertThat(engine.closes).containsExactly("TSS: no MNQ candle for 10 minutes");
    }

    // ── config ──────────────────────────────────────────────────────────

    @Test void theBootLineAndTheChecks() {
        assertThat(TssConfig.defaults().summary()).isEqualTo(
                "TSS (20 MNQ, target $500 / stop $1,667 a trade, windows ASIA_OPEN+LONDON_OPEN, mode SHADOW, day cap $1,500, stops after 1 loss)");
        assertThat(TssConfig.defaults().targetDistance()).isEqualTo(12.5);
        assertThat(TssConfig.defaults().stopDistance()).isEqualTo(41.75);
        assertThat(TssConfig.defaults().riskDollars()).isEqualTo(1670);
        assertThat(config(List.of(TssWindow.ASIA_OPEN), TssDirection.WINDOW_TREND, 0, 0, 0, TssConfig.Mode.LIVE).summary())
                .isEqualTo("TSS (20 MNQ, target $500 / stop $1,667 a trade, windows ASIA_OPEN, mode LIVE, day cap off, stops after no loss count)");
        assertThatThrownBy(() -> new TssConfig(List.of(TssWindow.ASIA_OPEN), 3, TssDirection.WINDOW_TREND, 0, 500, 1667, 0, 0, 0, 0, TssConfig.Mode.SHADOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.contracts=0");
        assertThatThrownBy(() -> new TssConfig(List.of(TssWindow.ASIA_OPEN), 3, TssDirection.WINDOW_TREND, 51, 500, 1667, 0, 0, 0, 0, TssConfig.Mode.SHADOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.contracts=51");
        assertThatThrownBy(() -> new TssConfig(List.of(), 3, TssDirection.WINDOW_TREND, 20, 500, 1667, 0, 0, 0, 0, TssConfig.Mode.SHADOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.windows");
        assertThatThrownBy(() -> new TssConfig(List.of(TssWindow.ASIA_OPEN), 0, TssDirection.WINDOW_TREND, 20, 500, 1667, 0, 0, 0, 0, TssConfig.Mode.SHADOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tss.legsPerWindow");
        assertThatThrownBy(() -> new TssConfig(List.of(TssWindow.ASIA_OPEN), 3, TssDirection.WINDOW_TREND, 20, 4, 1667, 0, 0, 0, 0, TssConfig.Mode.SHADOW))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("less than one tick");
    }

    @Test void liveRiskLimitsFollowTheTradeAndRefuseAStopAboveTheDailyLoss() {
        var base = com.topstep.trading.domain.RiskLimits.topstep50k();   // DLL $1,000
        TssConfig small = new TssConfig(List.of(TssWindow.ASIA_OPEN), 3, TssDirection.WINDOW_TREND, 10, 250, 833, 0, 0, 0, 0, TssConfig.Mode.LIVE);
        var limits = small.riskLimits(base);
        assertThat(limits.getRiskPerTrade()).isEqualTo(small.riskDollars());
        assertThat(limits.getMaxContracts()).isEqualTo(10);
        assertThat(limits.getRrFloor()).isZero();
        assertThat(limits.getMaxDailyLoss()).isEqualTo(1000);
        assertThat(TssConfig.defaults().riskLimits(base)).as("SHADOW leaves the limits alone").isSameAs(base);
        TssConfig big = config(List.of(TssWindow.ASIA_OPEN), TssDirection.WINDOW_TREND, 0, 0, 0, TssConfig.Mode.LIVE);
        assertThatThrownBy(() -> big.riskLimits(base)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("one stop risks $1670").hasMessageContaining("daily loss limit of $1000");
    }
}
