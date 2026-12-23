package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.strategy.TradeTier;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Account rules. Every setup here is a long at 100 with a 10-point stop that loses in the next bar. */
class AccountSimTest {

    private static final AccountSim.Variant SINGLE = new AccountSim.Variant(AccountSim.Entry.SINGLE, FillModel.Exit.T1, "");

    /** {@code days} trading days with {@code perDay} losing setups each, 10:00 ET on. */
    private static AccountSim.Result losses(int days, int perDay, AccountSim.Rules rules) {
        List<BarFiles.Raw> bars = new ArrayList<>();
        for (int d = 0; d < days; d++) {
            long t = Instant.parse("2026-09-22T14:00:00Z").getEpochSecond() + d * 86400L;
            for (int k = 0; k < perDay; k++) {
                bars.add(new BarFiles.Raw(t + k * 120L, "", 105, 106, 104, 105, 1));
                bars.add(new BarFiles.Raw(t + k * 120L + 60, "", 105, 106, 89, 90, 1));
            }
        }
        BarSeries b = BarSeries.build("MNQ", bars);
        List<Setup> setups = new ArrayList<>();
        for (int i = 0; i < b.n; i += 2) {
            setups.add(new Setup(i, new SetupSnapshot("MNQ", OrderSide.BUY, b.time(i), 100, 90, 120, 130, 98, 102, 95, 105, 5, Map.of()),
                    TradeTier.TIER_2, 0, Map.of(), Map.of()));
        }
        return new AccountSim(b, new FillModel(b, new FillModel.Params(1, 1, 90)), rules).run(SINGLE, setups);
    }

    private static AccountSim.Rules rules(double dailyStop, double maxLoss, int perDay) {
        return new AccountSim.Rules(new AccountSim.Account("T", 50_000, maxLoss, 50_000, dailyStop), 250, 6, perDay, 1.55);
    }

    @Test
    void lossCountsSlippageAndCommissionAndStaysInTheBudget() {
        AccountSim.Trade t = losses(1, 1, rules(1000, 2000, 3)).trades.get(0);
        assertThat(t.fill().qty).as("$20 a contract, capped at 6").isEqualTo(6);
        assertThat(t.risk()).isEqualTo(120);
        assertThat(t.net()).isEqualTo(-(6 * 10.25 * 2 + 6 * 2 * 1.55));
    }

    @Test
    void threeTradesADayThenADailyStop() {
        AccountSim.Result cap = losses(2, 5, rules(1000, 2000, 3));
        assertThat(cap.trades).hasSize(6);
        assertThat(cap.notTraded).containsEntry("trades per day cap", 4);
        // $141.60 a loss; the $200 stop leaves $58.40 of room, so the second trade shrinks to fit it
        AccountSim.Result stop = losses(1, 5, rules(200, 2000, 9));
        assertThat(stop.trades).hasSize(2);
        assertThat(stop.trades.get(1).fill().qty).isEqualTo(2);
        assertThat(stop.net()).isGreaterThan(-200);
    }

    @Test
    void aSpentAccountIsReplacedTheNextDaySoLaterDataStillCounts() {
        AccountSim.Result r = losses(10, 3, rules(1000, 500, 3));
        assertThat(r.accountsLost).isGreaterThan(1);
        assertThat(r.trades.get(r.trades.size() - 1).setup().bar).isGreaterThan(40);
    }
}
