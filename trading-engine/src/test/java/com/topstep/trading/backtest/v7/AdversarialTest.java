package com.topstep.trading.backtest.v7;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.entry.EntryLadder.Rung;
import com.topstep.trading.strategy.TradeTier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Reviewer's tests: cases built to make the backtest flatter itself, each with the answer worked out by
 * hand. Long at 100, stop 90, T1 120, final 130 unless a test says otherwise. Synthetic bars; no result
 * here says anything about the strategy.
 */
class AdversarialTest {

    private static final String TEN_ET = "2026-09-22T14:00:00Z";
    private static final double[] DECISION = {105, 106, 95, 105};
    private static final double[] FILL = {105, 106, 99, 104};
    private static final FillModel.Params PARAMS = new FillModel.Params(1, 1, 90);

    private static BarSeries bars(String start, double[]... ohlc) {
        long t = Instant.parse(start).getEpochSecond();
        List<BarFiles.Raw> r = new ArrayList<>();
        for (double[] x : ohlc) {
            r.add(new BarFiles.Raw(t, "", x[0], x[1], x[2], x[3], 1));
            t += 60;
        }
        return BarSeries.build("MNQ", r);
    }

    private static Setup setup(BarSeries b, OrderSide side, double entry, double stop, double t1, double fin) {
        return new Setup(0, new SetupSnapshot("MNQ", side, b.time(0), entry, stop, t1, fin, entry, entry, entry, entry, 6, Map.of()),
                TradeTier.TIER_2, 0, Map.of(), Map.of());
    }

    private static FillModel.Outcome longAt100(FillModel.Exit exit, int qty, String start, double[]... ohlc) {
        BarSeries b = bars(start, ohlc);
        Setup s = setup(b, OrderSide.BUY, 100, 90, 120, 130);
        return new FillModel(b, PARAMS).limits(s, List.of(new Rung(100, qty)), exit, 120, 130, Integer.MAX_VALUE);
    }

    @Test
    void aFirstTargetAndTheBreakevenStopInOneBarTakeTheRestOutAtTheStop() {
        // 4 contracts, TIER_2: 2 leave at 1R = 110. That bar's low is 100.50 = entry + 2 ticks, the new stop.
        // Nobody can know whether 100.50 traded before or after 110, so the other 2 leave at 100.50 - 1 tick.
        FillModel.Outcome o = longAt100(FillModel.Exit.LIVE, 4, TEN_ET, DECISION, FILL, new double[] {104, 111, 100.5, 108},
                new double[] {108, 131, 107, 130});
        assertThat(o.reason).isEqualTo("BREAKEVEN_STOP");
        assertThat(o.exitBar).isEqualTo(2);
        assertThat(o.points).isEqualTo(2 * 10 + 2 * 0.25);
        // One tick higher and the stop was provably not touched: the runners live on to 2R and 3R.
        FillModel.Outcome clear = longAt100(FillModel.Exit.LIVE, 4, TEN_ET, DECISION, FILL, new double[] {104, 111, 100.75, 108},
                new double[] {108, 131, 107, 130});
        assertThat(clear.reason).isEqualTo("TARGET");
        assertThat(clear.points).isEqualTo(2 * 10 + 20 + 30);
    }

    @Test
    void aTargetThatIsOnlyTouchedDoesNotPay() {
        // high = 120.00 exactly, then the stop: the trade is a full loss of 10 points and one tick.
        FillModel.Outcome o = longAt100(FillModel.Exit.T1, 1, TEN_ET, DECISION, FILL, new double[] {104, 120, 103, 119},
                new double[] {119, 119, 90, 91});
        assertThat(o.reason).isEqualTo("STOP");
        assertThat(o.points).isEqualTo(-10.25);
    }

    @Test
    void aRallyInsideTheEntryBarEarnsNothing() {
        // The order arrives with price at 95: in at 95.25. The same bar runs to 125 (T1 is 120): ignored.
        // The next bar opens at 124 and falls through the stop: out at 89.75, not at the open.
        FillModel.Outcome o = longAt100(FillModel.Exit.T1, 1, TEN_ET, DECISION, new double[] {95, 125, 94, 124}, new double[] {124, 124, 89, 95});
        assertThat(o.reason).isEqualTo("STOP");
        assertThat(o.avgEntry).isEqualTo(95.25);
        assertThat(o.points).isEqualTo(89.75 - 95.25);
        assertThat(o.mfe).as("no favourable excursion is credited in the fill bar").isZero();
    }

    @Test
    void aGapThroughEveryRungAndTheStopCostsMoreThanThePlan() {
        // Rung 102 x3 fills first. The next bar opens at 85, below the other rungs AND the stop at 90.
        // Rungs 100 x2 and 98 x1 fill at their limits (never better), and all 6 leave at 85 - 1 tick.
        BarSeries b = bars(TEN_ET, DECISION, new double[] {105, 106, 101, 103}, new double[] {85, 86, 84, 85});
        Setup s = setup(b, OrderSide.BUY, 100, 90, 120, 130);
        FillModel fills = new FillModel(b, PARAMS);
        FillModel.Outcome o = fills.limits(s, List.of(new Rung(102, 3), new Rung(100, 2), new Rung(98, 1)), FillModel.Exit.LIVE, 120, 130, Integer.MAX_VALUE);
        assertThat(o.rungQty).containsExactly(3, 2, 1);
        assertThat(o.riskPoints).isEqualTo(3 * 12 + 2 * 10 + 8);
        assertThat(o.points).isEqualTo(6 * 84.75 - (3 * 102 + 2 * 100 + 98));
        AccountSim.Trade t = new AccountSim(b, fills, rules(1000, 2000, 3)).trade(s, o);
        assertThat(t.net()).as("$2 a point, $1.55 a side a contract").isCloseTo(-95.5 * 2 - 6 * 2 * 1.55, within(1e-9));
        assertThat(t.r()).as("worse than -1R: 209.60 lost on 128 planned").isCloseTo(-209.6 / 128, within(1e-9));
    }

    @Test
    void aPositionStillOpenWhenTheDataEndsIsSoldAtTheLastCloseLessATick() {
        FillModel.Outcome o = longAt100(FillModel.Exit.T1, 1, TEN_ET, DECISION, FILL, new double[] {104, 108, 103, 107});
        assertThat(o.reason).isEqualTo("END_OF_DATA");
        assertThat(o.points).isEqualTo(107 - 0.25 - 100);
    }

    @Test
    void aPositionIsNeverCarriedIntoTheNextContract() {
        // The next contract trades 500 points higher. Read as one series that is a 500-point win; it is a roll.
        long t = Instant.parse(TEN_ET).getEpochSecond();
        BarSeries b = BarSeries.build("MNQ", List.of(new BarFiles.Raw(t, "A", 105, 106, 95, 105, 1), new BarFiles.Raw(t + 60, "A", 105, 106, 99, 104, 1),
                new BarFiles.Raw(t + 120, "B", 604, 625, 600, 620, 1)));
        Setup s = setup(b, OrderSide.BUY, 100, 90, 120, 130);
        FillModel.Outcome o = new FillModel(b, PARAMS).limits(s, List.of(new Rung(100, 1)), FillModel.Exit.T1, 120, 130, Integer.MAX_VALUE);
        assertThat(o.reason).isEqualTo("ROLL");
        assertThat(o.exitBar).isEqualTo(1);
        assertThat(o.points).isEqualTo(104 - 0.25 - 100);
    }

    @Test
    void theFlattenTimeFollowsChicagoInWinterToo() {
        // 14:45 CT is 19:45 UTC in summer and 20:45 UTC in winter.
        double[] far = {103, 125, 80, 90};
        assertThat(longAt100(FillModel.Exit.T1, 1, "2026-12-15T20:43:00Z", DECISION, FILL, far).reason).isEqualTo("FLATTEN_1445CT");
        assertThat(longAt100(FillModel.Exit.T1, 1, "2026-12-15T19:43:00Z", DECISION, FILL, far).reason).as("13:45 CT in winter: the stop works")
                .isEqualTo("STOP");
        // The trading day turns at 18:00 New York: 22:00 UTC in summer, 23:00 UTC in winter.
        BarSeries summer = bars("2026-09-22T21:59:00Z", DECISION, DECISION);
        BarSeries winter = bars("2026-12-15T22:59:00Z", DECISION, DECISION);
        BarSeries winterEarly = bars("2026-12-15T21:59:00Z", DECISION, DECISION);
        assertThat(summer.day[1] - summer.day[0]).isEqualTo(1);
        assertThat(winter.day[1] - winter.day[0]).isEqualTo(1);
        assertThat(winterEarly.day[1]).isEqualTo(winterEarly.day[0]);
    }

    private static AccountSim.Rules rules(double dailyStop, double maxLoss, int perDay) {
        return new AccountSim.Rules(new AccountSim.Account("T", 50_000, maxLoss, 50_000, dailyStop), 250, 6, perDay, 1.55);
    }

    @Test
    void aWinningShortPaysExactlyTheTargetLessCommission() {
        // Short at 100, stop 110, T1 80. $250 / $20 a contract = 12, capped at 6.
        BarSeries b = bars(TEN_ET, new double[] {95, 96, 94, 95}, new double[] {95, 100.5, 94, 96}, new double[] {96, 97, 79.5, 80});
        Setup s = setup(b, OrderSide.SELL, 100, 110, 80, 70);
        AccountSim.Result r = new AccountSim(b, new FillModel(b, PARAMS), rules(1000, 2000, 3))
                .run(new AccountSim.Variant(AccountSim.Entry.SINGLE, FillModel.Exit.T1, ""), List.of(s));
        AccountSim.Trade t = r.trades.get(0);
        assertThat(t.fill().qty).isEqualTo(6);
        assertThat(t.fill().avgEntry).isEqualTo(100);
        assertThat(t.fill().avgExit).isEqualTo(80);
        assertThat(t.net()).isCloseTo(6 * 20 * 2 - 6 * 2 * 1.55, within(1e-9));
        assertThat(t.r()).isCloseTo(221.4 / 120, within(1e-9));
    }

    @Test
    void theLossLimitShrinksTheNextTradeAndThenEndsTheAccount() {
        // Loss limit $300. Each setup is a long at 100 that stops at 90 in the next bar: 10.25 points x $2
        // + $3.10 = $23.60 a contract. Trade 1: 6 contracts, -141.60, room 158.40. Trade 2: 158.40 / $20
        // = 7, capped at 6, -141.60, room 16.80. Setup 3: not one contract fits: the account is spent.
        List<BarFiles.Raw> raw = new ArrayList<>();
        long t = Instant.parse(TEN_ET).getEpochSecond();
        for (int k = 0; k < 4; k++) {
            raw.add(new BarFiles.Raw(t + k * 120L, "", 105, 106, 104, 105, 1));
            raw.add(new BarFiles.Raw(t + k * 120L + 60, "", 105, 106, 89, 90, 1));
        }
        BarSeries b = BarSeries.build("MNQ", raw);
        List<Setup> setups = new ArrayList<>();
        for (int i = 0; i < b.n; i += 2) {
            setups.add(new Setup(i, new SetupSnapshot("MNQ", OrderSide.BUY, b.time(i), 100, 90, 120, 130, 100, 100, 100, 100, 6, Map.of()),
                    TradeTier.TIER_2, 0, Map.of(), Map.of()));
        }
        AccountSim.Result r = new AccountSim(b, new FillModel(b, PARAMS), rules(1000, 300, 9))
                .run(new AccountSim.Variant(AccountSim.Entry.SINGLE, FillModel.Exit.T1, ""), setups);
        assertThat(r.trades).hasSize(2);
        assertThat(r.net()).isCloseTo(-283.2, within(1e-9));
        assertThat(r.maxDrawdown()).isCloseTo(283.2, within(1e-9));
        assertThat(r.accountsLost).isEqualTo(1);
        assertThat(r.notTraded).containsEntry("stop too wide for budget", 1).containsEntry("account lost today", 1);
    }

    @Test
    void deflatedSharpeOfAKnownSample() {
        // 120 trades of +1R and 80 of -1R: mean 0.2, sd sqrt(192/199), Sharpe 0.203613, skew -0.405190,
        // kurtosis 1.155029, so the denominator is 1.084109 and z = 0.203613 * sqrt(199) / 1.041206 = 2.7586.
        double[] r = new double[200];
        Arrays.fill(r, 0, 120, 1);
        Arrays.fill(r, 120, 200, -1);
        assertThat(Stats.deflatedSharpe(r, new double[] {0.2}, 1)).isCloseTo(0.997098, within(1e-5));
        // 10 trials, spread of the trials below sampling noise 1/sqrt(199): expected best of 10 = 0.111620.
        assertThat(Stats.deflatedSharpe(r, new double[] {0.20, 0.21}, 10)).isCloseTo(0.893684, within(1e-4));
        // 10 trials with a spread of 0.1 between them.
        assertThat(Stats.deflatedSharpe(r, new double[] {0.1, 0.3, 0.2}, 10)).isCloseTo(0.734115, within(1e-4));
        assertThat(Stats.verdict(new Stats.Summary(200, 0.6, 0.2, 0, 1.5, 2.8, 0.05, 0.35), new Stats.Summary(60, 0.6, 0.2, 0, 1.5, 1, 0, 0.4),
                0.893684, 750)).as("2.8 standard errors, but one of ten tries").startsWith("NO PROVEN EDGE");
    }

    @Test
    void theIntervalResamplesDaysNotTrades() {
        // Day k (k = 0..9) holds 10 trades that all made k/10 R: trades inside a day are copies of each other.
        // Mean 0.45. Treated as 100 independent trades the 95% interval would be about +-0.057; with only
        // 10 independent days it is about +-0.18.
        BarSeries b = bars(TEN_ET, DECISION);
        List<AccountSim.Trade> trades = new ArrayList<>();
        for (int k = 0; k < 10; k++) {
            Instant day = Instant.parse(TEN_ET).plusSeconds(k * 7 * 86400L);
            Setup s = new Setup(0, new SetupSnapshot("MNQ", OrderSide.BUY, day, 100, 90, 120, 130, 100, 100, 100, 100, 1, Map.of()),
                    TradeTier.TIER_2, 0, Map.of(), Map.of());
            for (int j = 0; j < 10; j++) trades.add(new AccountSim.Trade(s, new FillModel.Outcome(), k / 10.0, 1));
        }
        assertThat(b.n).isEqualTo(1);
        double[] ci = Stats.bootstrap(trades);
        assertThat(ci[0]).isBetween(0.24, 0.31);
        assertThat(ci[1]).isBetween(0.59, 0.66);
    }

    // ── the real tape: features must not move when the future is removed ──

    @TempDir Path dir;

    private static Path cut(Path tape, Path out, Instant before) throws IOException {
        ObjectMapper json = new ObjectMapper();
        ArrayNode kept = json.createArrayNode();
        for (JsonNode bar : json.readTree(tape.toFile())) {
            if (Instant.parse(bar.get("t").asText()).isBefore(before)) kept.add(bar);
        }
        json.writeValue(out.toFile(), kept);
        return out;
    }

    private static List<String> known(String setupsCsv) {
        String[] lines = setupsCsv.split("\n");
        int y = Arrays.asList(lines[0].split(",")).indexOf("y_filled");
        assertThat(y).isGreaterThan(20);
        List<String> out = new ArrayList<>();
        for (String l : lines) out.add(String.join(",", Arrays.copyOf(l.split(",", -1), y)));
        return out;
    }

    @Test
    void everyColumnBeforeTheLabelsIsTheSameWithoutTheFuture() throws IOException {
        Path tape = Path.of("src/test/resources/tape");
        AdvisorChain none = new AdvisorChain(List.of());
        String full = V7Backtest.run(V7Backtest.Options.parse("--mnq", tape.resolve("real_MNQ_1m.json").toString(),
                "--mes", tape.resolve("real_MES_1m.json").toString()), none).report().setups();
        // The 5th setup is decided on the close of the 15:33 bar. Keep nothing after that bar.
        Instant end = Instant.parse("2026-09-25T15:34:00Z");
        String early = V7Backtest.run(V7Backtest.Options.parse("--mnq", cut(tape.resolve("real_MNQ_1m.json"), dir.resolve("real_MNQ_1m.json"), end).toString(),
                "--mes", cut(tape.resolve("real_MES_1m.json"), dir.resolve("real_MES_1m.json"), end).toString()), none).report().setups();
        assertThat(known(early)).hasSize(6).containsExactlyElementsOf(known(full).subList(0, 6));
        assertThat(early.split("\n")[5]).as("with no later bar the 5th setup has no fill and no outcome").contains(",0,,,NO_SESSION,");
    }
}
