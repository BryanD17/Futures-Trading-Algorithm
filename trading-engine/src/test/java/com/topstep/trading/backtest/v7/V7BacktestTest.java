package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.Advice;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.advice.SignalAdvisor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** The whole run on the repo's one-week real tape. Checks the machinery; says nothing about an edge. */
class V7BacktestTest {

    private static final Path TAPE = Path.of("src/test/resources/tape");

    @TempDir Path dir;

    private static V7Backtest.Run run(AdvisorChain chain, String... more) throws IOException {
        List<String> a = new ArrayList<>(List.of("--mnq", TAPE.resolve("real_MNQ_1m.json").toString(), "--mes", TAPE.resolve("real_MES_1m.json").toString()));
        a.addAll(List.of(more));
        return V7Backtest.run(V7Backtest.Options.parse(a.toArray(new String[0])), chain);
    }

    private static final AdvisorChain NONE = new AdvisorChain(List.of());

    private static AdvisorChain skipShorts() {
        return new AdvisorChain(List.of(new SignalAdvisor() {
            @Override public String name() { return "trend"; }
            @Override public Advice advise(SetupSnapshot s) {
                Map<String, Double> f = Map.of("trend.up", 1.0);
                return s.isLong() ? Advice.pass("trend", "", f) : Advice.skip("trend", "short", f);
            }
        }));
    }

    /** Same columns as the oracle: time, side, entry, stop, t1, t2, size. */
    private static String key(Setup s) {
        return String.format(Locale.ROOT, "%s,%s,%.2f,%.2f,%.2f,%.2f,%d", s.snap.decisionTime(), s.snap.side(), s.snap.entry(), s.snap.stop(),
                s.snap.target1(), s.target2, s.snap.quantity());
    }

    @Test
    void setupsEqualTheParityOracle() throws IOException {
        List<String> oracle = new ArrayList<>();
        for (String l : Files.readAllLines(Path.of("../parity/java_signals.csv")).stream().skip(1).toList()) {
            String[] c = l.split(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)", -1);
            oracle.add(String.join(",", c[12], c[1], c[2], c[3], c[4], c[5], c[6]));
        }
        assertThat(run(NONE).replay().setups()).extracting(V7BacktestTest::key).containsExactlyElementsOf(oracle).hasSize(8);
    }

    @Test
    void twoRunsWriteIdenticalBytes() throws IOException {
        run(NONE).report().write(dir.resolve("a"));
        run(NONE).report().write(dir.resolve("b"));
        for (String f : List.of("report.md", "trades.csv", "setups.csv")) {
            assertThat(dir.resolve("a").resolve(f)).hasSameBinaryContentAs(dir.resolve("b").resolve(f));
        }
    }

    @Test
    void decisionsDoNotChangeWhenTheFutureIsCutOff() throws IOException {
        V7Backtest.Run full = run(NONE);
        long cut = Instant.parse("2026-09-25T15:34:00Z").getEpochSecond(); // the 5th setup is decided at this moment
        BarSeries mnq = BarSeries.build("MNQ", BarFiles.load(TAPE.resolve("real_MNQ_1m.json"), "MNQ").stream().filter(b -> b.ts() < cut).toList());
        BarSeries mes = BarSeries.build("MES", BarFiles.load(TAPE.resolve("real_MES_1m.json"), "MES").stream().filter(b -> b.ts() < cut).toList());
        List<Setup> early = new SignalReplay(mnq, mes, 30, 90, NONE, List.of()).run().setups();
        assertThat(early).hasSize(5).extracting(s -> s.snap).containsExactlyElementsOf(full.replay().setups().subList(0, 5).stream().map(s -> s.snap).toList());
    }

    @Test
    void entriesNeverComeBeforeTheDecisionAndTradesNeverOverlap() throws IOException {
        V7Backtest.Run r = run(NONE);
        for (AccountSim.Result v : r.results().values()) {
            int free = -1;
            for (AccountSim.Trade t : v.trades) {
                boolean market = v.variant.entry() == AccountSim.Entry.MARKET_5M_CLOSE;
                assertThat(t.fill().entryBar).isGreaterThanOrEqualTo(t.setup().bar + (market ? 0 : 1));
                assertThat(t.setup().bar).isGreaterThanOrEqualTo(free);
                free = t.fill().exitBar;
            }
        }
    }

    @Test
    void shadowChangesNothingAndActiveOnlyRemoves() throws IOException {
        V7Backtest.Run r = run(skipShorts(), "--advisors", "trend=SHADOW", "--advisors", "trend=ACTIVE");
        String plain = trades(r, "");
        assertThat(trades(r, "trend=SHADOW")).isEqualTo(plain);
        assertThat(r.results().get(new AccountSim.Variant(AccountSim.Entry.SINGLE, FillModel.Exit.T1, "trend=ACTIVE")).trades)
                .isNotEmpty().allMatch(t -> t.setup().isLong());
        assertThat(r.report().setups()).contains("trend.up").contains("adv2_skip");
        assertThat(System.getProperty("advisor.trend.mode")).as("modes are restored").isNull();
    }

    @Test
    void theRealTrendAdvisorIsFedAndSeesOnlyCompletedDays() throws IOException {
        System.setProperty("trend.emaDays", "2"); // the tape has 6 days; the default of 20 would never warm up
        try {
            V7Backtest.Run r = run(new AdvisorChain(List.of(new com.topstep.trading.advice.TrendAdvisor())), "--advisors", "trend=SHADOW");
            BarSeries b = r.bars();
            for (Setup s : r.replay().setups()) {
                // Worked out again here from the bars of EARLIER trading days only: close of each day = its last bar before 17:00 ET.
                List<Double> closes = new ArrayList<>();
                for (int i = 0; i < b.n && b.day[i] < b.day[s.bar]; i++) {
                    boolean last = b.day[i + 1] != b.day[i] || b.time(i + 1).atZone(com.topstep.trading.strategy.session.SessionClassifier.ET).getHour() == 17;
                    if (last && b.time(i).atZone(com.topstep.trading.strategy.session.SessionClassifier.ET).getHour() != 17) closes.add(b.close[i]);
                }
                assertThat(closes.size()).isGreaterThanOrEqualTo(2);
                double ema = (closes.get(0) + closes.get(1)) / 2;
                for (double c : closes.subList(2, closes.size())) ema += 2.0 / 3 * (c - ema);
                assertThat(s.advice.get("trend=SHADOW").features().get("trend.dailySign")).as("setup at %s", b.time(s.bar))
                        .isEqualTo(Math.signum(closes.get(closes.size() - 1) - ema));
            }
            assertThat(r.report().markdown()).contains("| trend=SHADOW | 8 | 0 | 0 | 0 |");
        } finally {
            System.clearProperty("trend.emaDays");
        }
    }

    @Test
    void anAdvisorWithoutDataIsReportedAsSuch() throws IOException {
        // Default 20-day EMA on a 6-day tape: the advisor answers "warm-up" every time. That is not a test of the advisor.
        V7Backtest.Run r = run(new AdvisorChain(List.of(new com.topstep.trading.advice.TrendAdvisor())), "--advisors", "trend=ACTIVE");
        assertThat(r.report().markdown()).contains("| trend=ACTIVE | 0 | 0 | 0 | 0 |").contains("No advisor had data for trend=ACTIVE");
        assertThat(trades(r, "trend=ACTIVE")).isEqualTo(trades(r, ""));
    }

    private static String trades(V7Backtest.Run r, String advisors) {
        StringBuilder s = new StringBuilder();
        r.results().forEach((v, x) -> {
            if (v.advisors().equals(advisors)) x.trades.forEach(t -> s.append(v.entry()).append(v.exit()).append(t.setup().bar).append(' ').append(t.net()).append('\n'));
        });
        return s.toString();
    }

    @Test
    void aRollGapIsNotAPriceMove() throws IOException {
        // The same tape, but the last two days are "the next contract", 700 points higher.
        long roll = Instant.parse("2026-09-27T22:00:00Z").getEpochSecond();
        BarSeries mnq = BarSeries.build("MNQ", rolled("MNQ", roll, 700));
        BarSeries mes = BarSeries.build("MES", rolled("MES", roll, 50));
        assertThat(mnq.seg[mnq.n - 1]).isEqualTo(1);
        List<Setup> plain = run(NONE).replay().setups();
        List<Setup> s = new SignalReplay(mnq, mes, 30, 90, NONE, List.of()).run().setups();
        double gap = mnq.shift(0, 1);
        assertThat(gap).isBetween(600.0, 800.0);
        // Before the roll nothing changes; after it no level is off by anything like the gap.
        assertThat(s.subList(0, 5)).extracting(V7BacktestTest::key).containsExactlyElementsOf(plain.subList(0, 5).stream().map(V7BacktestTest::key).toList());
        for (Setup x : s.subList(5, s.size())) {
            assertThat(Math.abs(x.snap.entry() - mnq.close[x.bar])).isLessThan(100);
            assertThat(Math.abs(x.snap.finalTarget() - x.snap.entry())).isLessThan(500);
        }
        assertThat(s.size()).isGreaterThan(5);
    }

    @Test
    void advisorsNeverGetABarLaterThanTheDecisionAndGetOldDaysOnTheNewContractsScale() throws IOException {
        long roll = Instant.parse("2026-09-27T22:00:00Z").getEpochSecond();
        BarSeries mnq = BarSeries.build("MNQ", rolled("MNQ", roll, 700));
        BarSeries mes = BarSeries.build("MES", rolled("MES", roll, 50));
        List<com.topstep.trading.domain.Candle> fed = new ArrayList<>();
        List<String> late = new ArrayList<>();
        int[] asked = {0};
        AdvisorChain spy = new AdvisorChain(List.of(new SignalAdvisor() {
            @Override public String name() { return "trend"; }
            @Override public void onCandle(com.topstep.trading.domain.Candle c) { fed.add(c); }
            @Override public Advice advise(SetupSnapshot s) {
                asked[0]++;
                Instant newest = fed.get(fed.size() - 1).getTimestamp();
                if (!newest.equals(s.decisionTime())) late.add(s.decisionTime() + " saw " + newest);
                return Advice.pass("trend", "", Map.of());
            }
        }));
        // No strategy warm-up after the roll, so only the restated daily closes carry history across it.
        new SignalReplay(mnq, mes, 0, 90, spy, List.of(SignalReplay.Scenario.parse("trend=SHADOW"))).run();
        assertThat(asked[0]).isGreaterThan(5);
        assertThat(late).as("the newest bar an advisor holds is the deciding bar").isEmpty();
        // Friday's last bar before the 17:00 ET break, as fed the first time and as restated for the new contract.
        int friday = mnq.firstAtOrAfter(Instant.parse("2026-09-25T21:00:00Z").getEpochSecond()) - 1;
        double gap = mnq.shift(0, 1);
        assertThat(fed.stream().filter(c -> c.getSymbol().equals("MNQ") && c.getTimestamp().equals(mnq.time(friday))).map(c -> c.getClose()))
                .containsExactly(mnq.close[friday], mnq.close[friday] + gap);
    }

    private static List<BarFiles.Raw> rolled(String root, long roll, double gap) throws IOException {
        return BarFiles.load(TAPE.resolve("real_" + root + "_1m.json"), root).stream().map(b -> {
            double g = b.ts() >= roll ? gap : 0;
            return new BarFiles.Raw(b.ts(), g > 0 ? "2" : "1", b.open() + g, b.high() + g, b.low() + g, b.close() + g, b.volume());
        }).toList();
    }

    /** The training allow-list of tools/train_model.py (package 08), without setup.* which both sides derive themselves. */
    private static final List<String> MODEL_INPUTS = List.of(
            "core.raidScore", "core.tier", "core.rrT1", "core.stopTicks", "core.rangeTicks", "core.atr",
            "core.primeKillzone", "core.smt", "core.session", "core.hourEt", "core.minutesSinceSweep",
            "news.minutesToNext", "news.minutesSinceLast", "news.agreement",
            "trend.withTrade", "trend.distancePct",
            "orderflow.divergence", "orderflow.absorption", "orderflow.volume",
            "gex.netSign", "gex.distToFlipPct", "gex.callWallTicks", "gex.putWallTicks", "gex.entryAtWall");

    /** Every advisor of the live chain, each on a history file. The numbers in the files are made up: this checks names and plumbing. */
    @Test
    void everyAdvisorRunsOnHistoryAndSetupsCsvCarriesTheLiveFeatureNames() throws IOException {
        Path news = Files.writeString(dir.resolve("news.csv"), "date,time,name,currency,impact,category,forecast,actual,previous,unit\n"
                + "2026-09-21,08:30,Consumer Price Index,USD,HIGH,INFLATION,0.3,0.5,0.2,%\n"
                + "2026-09-25,10:00,Consumer Price Index,USD,HIGH,INFLATION,0.3,0.2,0.2,%\n"
                + "2026-09-30,08:30,Producer Price Index,USD,HIGH,INFLATION,0.3,,0.2,%\n");
        Path gex = Files.writeString(dir.resolve("gex.csv"), "asOf,underlying,spot,futuresPrice,netGex,callWall,putWall,flip\n"
                + "2026-09-25T13:00:00Z,NDX,30800,30800,1000000,31000,30700,30750\n");
        StringBuilder t = new StringBuilder("ts_event,instrument_id,action,side,price,size\n");
        for (int i = 0; i < 1800; i++) t.append(Instant.parse("2026-09-25T15:10:00Z").plusSeconds(i)).append(",1,T,").append(i % 3 == 0 ? 'A' : 'B').append(",30840.25,1\n");
        Path trades = Files.writeString(dir.resolve("trades.csv"), t);
        Map<String, String> keys = Map.of("news.calendarFile", news.toString(), "gex.file", gex.toString(), "trend.emaDays", "2");
        keys.forEach(System::setProperty);
        try {
            String on = "news=SHADOW,trend=SHADOW,orderflow=SHADOW,gex=SHADOW";
            String[] args = {"--advisors", on, "--trades", trades.toString()};
            V7Backtest.Run r = run(V7Backtest.chain(List.of(SignalReplay.Scenario.parse(on))), args);
            String header = r.report().setups().lines().findFirst().orElseThrow();
            assertThat(header.split(",")).containsAll(MODEL_INPUTS);
            Setup s = r.replay().setups().get(4);   // 2026-09-25 15:33 UTC, inside every file
            assertThat(s.advice.values().iterator().next().features().keySet()).containsAll(MODEL_INPUTS);
            assertThat(r.replay().setups()).extracting(V7BacktestTest::key)
                    .isEqualTo(run(NONE).replay().setups().stream().map(V7BacktestTest::key).toList());
        } finally {
            keys.keySet().forEach(System::clearProperty);
        }
    }
}
