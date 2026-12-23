package com.topstep.trading.backtest.v7;

import com.topstep.trading.advice.AdvisorChain;
import com.topstep.trading.advice.SetupSnapshot;
import com.topstep.trading.strategy.TradeTier;

import java.util.Map;

/**
 * One approved setup of the real strategy. {@code bar} is the index of the 1m bar whose CLOSE produced
 * the decision, so the first bar an order can fill on is {@code bar + 1}.
 */
final class Setup {
    final int bar;
    final SetupSnapshot snap;
    final TradeTier tier;
    final double target2;
    /** Text facts for the reports (session, pdArray, entryModel, ...), sorted by the writer's fixed order. */
    final Map<String, String> tags;
    /** Advisor outcome per scenario label; the plain strategy is not in here. */
    final Map<String, AdvisorChain.Result> advice;
    /** Bar on whose close the strategy withdrew the setup before any fill; MAX_VALUE = never. */
    int cancelBar = Integer.MAX_VALUE;

    Setup(int bar, SetupSnapshot snap, TradeTier tier, double target2, Map<String, String> tags,
          Map<String, AdvisorChain.Result> advice) {
        this.bar = bar;
        this.snap = snap;
        this.tier = tier;
        this.target2 = target2;
        this.tags = tags;
        this.advice = advice;
    }

    boolean isLong() { return snap.isLong(); }
}
