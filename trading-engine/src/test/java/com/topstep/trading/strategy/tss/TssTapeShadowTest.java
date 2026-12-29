package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.event.GateDecisionEvent;
import com.topstep.trading.event.StrategySignalEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A whole SHADOW week over the real MNQ tape (21-28 September 2026, EDT) with the defaults: the booked trades are fixed
 * numbers, computed once by hand from the fill rules, and nothing may ever be sent. Thirteen of fourteen trades reach
 * the target in this quiet week; docs/v8/TSS.md says why that proves nothing.
 */
class TssTapeShadowTest {

    @TempDir Path dir;

    /** Sends nothing, holds nothing, every candle is live. */
    static final class ShadowOnlyEngine implements TssTrader.Engine {
        Instant now = Instant.EPOCH;
        final List<GateDecisionEvent> telemetry = new ArrayList<>();
        @Override public Instant now() { return now; }
        @Override public boolean isLive(Instant candleTime) { return true; }
        @Override public int position() { return 0; }
        @Override public boolean entryResting() { return false; }
        @Override public String busy() { return null; }
        @Override public double entryPrice() { return Double.NaN; }
        @Override public double realizedPnl() { return 0; }
        @Override public void enter(StrategySignalEvent signal) { throw new AssertionError("SHADOW sent an order: " + signal.getReason()); }
        @Override public void cancelEntry(String why, Instant candleTime) { throw new AssertionError("SHADOW cancelled an order"); }
        @Override public void close(String why) { throw new AssertionError("SHADOW closed a position: " + why); }
        @Override public void telemetry(GateDecisionEvent event) { telemetry.add(event); }
    }

    static final String EXPECTED = String.join("\n",
            "mode,account,day,leg,side,contracts,entryTime,entryPrice,exitTime,exitPrice,how,pnl,dayPnl",
            "SHADOW,A,2026-09-21,\"LONDON_OPEN leg 1 (03:00)\",LONG,20,2026-09-21T07:05:00Z,30159.75,2026-09-21T07:53:00Z,30172.25,TARGET,500.00,500.00",
            "SHADOW,A,2026-09-22,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-09-22T00:05:00Z,30865.50,2026-09-22T00:10:00Z,30878.00,TARGET,500.00,500.00",
            "SHADOW,A,2026-09-22,\"ASIA_OPEN leg 2 (20:15)\",LONG,20,2026-09-22T00:20:00Z,30874.25,2026-09-22T00:29:00Z,30886.75,TARGET,500.00,1000.00",
            "SHADOW,A,2026-09-22,\"ASIA_OPEN leg 3 (20:30)\",LONG,20,2026-09-22T00:35:00Z,30881.75,2026-09-22T00:44:00Z,30894.25,TARGET,500.00,1500.00",
            "SHADOW,A,2026-09-23,\"ASIA_OPEN leg 1 (20:00)\",SHORT,20,2026-09-23T00:05:00Z,31047.25,2026-09-23T00:08:00Z,31034.75,TARGET,500.00,500.00",
            "SHADOW,A,2026-09-23,\"ASIA_OPEN leg 2 (20:15)\",SHORT,20,2026-09-23T00:20:00Z,31046.50,2026-09-23T00:22:00Z,31034.00,TARGET,500.00,1000.00",
            "SHADOW,A,2026-09-23,\"ASIA_OPEN leg 3 (20:30)\",SHORT,20,2026-09-23T00:35:00Z,31037.25,2026-09-23T00:51:00Z,31024.75,TARGET,500.00,1500.00",
            "SHADOW,A,2026-09-24,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-09-24T00:05:00Z,30755.25,2026-09-24T00:46:00Z,30713.25,STOP,-1680.00,-1680.00",
            "SHADOW,A,2026-09-25,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-09-25T00:05:00Z,30705.25,2026-09-25T00:23:00Z,30717.75,TARGET,500.00,500.00",
            "SHADOW,A,2026-09-25,\"ASIA_OPEN leg 3 (20:30)\",LONG,20,2026-09-25T00:35:00Z,30707.00,2026-09-25T01:09:00Z,30719.50,TARGET,500.00,1000.00",
            "SHADOW,A,2026-09-25,\"LONDON_OPEN leg 1 (03:00)\",LONG,20,2026-09-25T07:05:00Z,30872.00,2026-09-25T07:08:00Z,30884.50,TARGET,500.00,1500.00",
            "SHADOW,A,2026-09-28,\"ASIA_OPEN leg 1 (20:00)\",LONG,20,2026-09-28T00:05:00Z,30875.25,2026-09-28T00:13:00Z,30887.75,TARGET,500.00,500.00",
            "SHADOW,A,2026-09-28,\"ASIA_OPEN leg 2 (20:15)\",LONG,20,2026-09-28T00:20:00Z,30883.75,2026-09-28T00:24:00Z,30896.25,TARGET,500.00,1000.00",
            "SHADOW,A,2026-09-28,\"ASIA_OPEN leg 3 (20:30)\",SHORT,20,2026-09-28T00:35:00Z,30841.50,2026-09-28T00:37:00Z,30829.00,TARGET,500.00,1500.00");

    /** The tape is a flat JSON array of {t,o,h,l,c,v}; read without a JSON library so the test depends on nothing else. */
    static List<Candle> tape() throws Exception {
        try (InputStream in = TssTapeShadowTest.class.getResourceAsStream("/tape/real_MNQ_1m.json")) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("\"t\":\\s*\"([^\"]+)\",\\s*\"o\":\\s*([0-9.]+),\\s*\"h\":\\s*([0-9.]+),\\s*\"l\":\\s*([0-9.]+),\\s*\"c\":\\s*([0-9.]+),\\s*\"v\":\\s*([0-9]+)").matcher(json);
            List<Candle> out = new ArrayList<>();
            while (m.find()) {
                out.add(new Candle("MNQ", Instant.parse(m.group(1)), Double.parseDouble(m.group(2)), Double.parseDouble(m.group(3)),
                        Double.parseDouble(m.group(4)), Double.parseDouble(m.group(5)), Long.parseLong(m.group(6))));
            }
            assertThat(out).hasSize(7830);
            return out;
        }
    }

    private String run(Path stateDir, TssPhaseState.Phase phase, ShadowOnlyEngine engine) throws Exception {
        TssTrader t = new TssTrader(engine, TssConfig.defaults(), "A", stateDir, TssEntryGate.ALLOW, new TssPhaseState(phase));
        for (Candle c : tape()) {
            engine.now = c.getTimestamp().plusSeconds(61);
            t.onCandle(c);
        }
        t.onStop();
        return Files.readString(stateDir.resolve("tss.A.trades.csv")).strip();
    }

    @Test void aFundedWeekBooksFourteenFixedTradesAndSendsNothing() throws Exception {
        ShadowOnlyEngine engine = new ShadowOnlyEngine();
        String csv = run(dir.resolve("one"), TssPhaseState.Phase.FUNDED, engine);
        assertThat(csv).isEqualTo(EXPECTED);
        List<String> gates = engine.telemetry.stream().map(GateDecisionEvent::getGate).toList();
        assertThat(gates.stream().filter("SHADOW_ENTRY"::equals).count()).isEqualTo(14);
        assertThat(gates.stream().filter("SHADOW_EXIT"::equals).count()).isEqualTo(14);
        assertThat(gates.stream().filter("DAY_ENDED"::equals).count()).as("4 profit stops, 1 loss stop").isEqualTo(5);
        assertThat(gates).doesNotContain("TSS_ENTRY");
        assertThat(engine.telemetry).allMatch((GateDecisionEvent e) -> e.getReason().startsWith("TSS A SHADOW: "));
        String state = Files.readString(dir.resolve("one").resolve("tss.A.state"));
        assertThat(state).contains("phase.phaseProfit=4820.0", "phase.phase=FUNDED", "phase.bestEarlier=1500.0", "day=2026-09-28",
                "ended=DAILY PROFIT STOP: the day was up +$1,500.00, limit $1,500.00");
        // Deterministic: the same tape gives the same book.
        assertThat(run(dir.resolve("two"), TssPhaseState.Phase.FUNDED, new ShadowOnlyEngine())).isEqualTo(csv);
    }

    @Test void anEvalWeekStopsAtTheThreeThousandTarget() throws Exception {
        ShadowOnlyEngine engine = new ShadowOnlyEngine();
        String csv = run(dir, TssPhaseState.Phase.EVAL, engine);
        assertThat(csv.lines().toList()).isEqualTo(EXPECTED.lines().limit(7).toList());
        assertThat(Files.readString(dir.resolve("tss.A.state"))).contains("phase.phaseProfit=3000.0", "phase.finished=true");
        assertThat(engine.telemetry.stream().filter(e -> e.getGate().equals("TSS_SKIP_DAY_ENDED") && e.getReason().contains("EVAL PASSED")).count())
                .as("every later leg is skipped with the reason").isGreaterThan(10);
    }
}
