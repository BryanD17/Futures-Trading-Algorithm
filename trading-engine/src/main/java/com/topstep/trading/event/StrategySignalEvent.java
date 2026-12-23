package com.topstep.trading.event;

import com.topstep.trading.domain.OrderSide;
import com.topstep.trading.strategy.LiveStrategy;
import com.topstep.trading.strategy.TradeTier;
import java.util.Objects;

/**
 * Event emitted when the strategy generates a trading signal.
 *
 * Enhanced to include:
 * - Trade tier (quality level)
 * - Dynamic R:R based on tier
 * - Quantity (from volatility-adaptive sizing)
 * - Partial profit targets
 */
public class StrategySignalEvent extends BaseEvent {
    private final SignalType signalType;
    private final String symbol;
    private final OrderSide side;
    private final double entryPrice;
    private final double stopPrice;
    private final double targetPrice;
    private final String reason;

    // Enhanced fields
    private final TradeTier tier;
    private final int quantity;
    private final double riskRewardRatio;
    private final double[][] partialProfitTargets;  // [[R-multiple, % to close], ...]
    private final boolean wasPromoted;  // True if artificially promoted to higher tier
    // AGENT-05 (V5 RC-15): MARKET time of the candle that produced this
    // signal. The warmup guard compares this (never the wall-clock creation
    // stamp of BaseEvent). Null only when no candle context was known.
    private final java.time.Instant candleTime;
    /** V7: zone, targets and features of the setup; null for strategies that do not provide it. */
    private final com.topstep.trading.advice.SetupSnapshot snapshot;
    private final LiveStrategy strategy;

    /**
     * Original constructor for backward compatibility.
     */
    public StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                               double entryPrice, double stopPrice, double targetPrice, String reason) {
        this(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
             TradeTier.TIER_2, 1, 2.0, null, false);
    }

    /**
     * Enhanced constructor with tier and quantity.
     */
    public StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                               double entryPrice, double stopPrice, double targetPrice, String reason,
                               TradeTier tier, int quantity) {
        this(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
             tier, quantity, tier.getRiskRewardRatio(), tier.getPartialProfitTargets(), false);
    }

    /**
     * Enhanced constructor with tier, quantity, and wasPromoted flag.
     */
    public StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                               double entryPrice, double stopPrice, double targetPrice, String reason,
                               TradeTier tier, int quantity, boolean wasPromoted) {
        this(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
             tier, quantity, tier.getRiskRewardRatio(), tier.getPartialProfitTargets(), wasPromoted);
    }

    /**
     * Full constructor with all enhanced fields.
     */
    public StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                               double entryPrice, double stopPrice, double targetPrice, String reason,
                               TradeTier tier, int quantity, double riskRewardRatio,
                               double[][] partialProfitTargets, boolean wasPromoted) {
        this(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
             tier, quantity, riskRewardRatio, partialProfitTargets, wasPromoted,
             SignalCandleClock.current());
    }

    /**
     * AGENT-05 (V5 RC-15): full constructor with an explicit candle time.
     * The other constructors default {@code candleTime} to
     * {@link SignalCandleClock#current()} (the candle being dispatched on
     * the emitting thread).
     */
    public StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                               double entryPrice, double stopPrice, double targetPrice, String reason,
                               TradeTier tier, int quantity, double riskRewardRatio,
                               double[][] partialProfitTargets, boolean wasPromoted,
                               java.time.Instant candleTime) {
        this(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason, tier, quantity,
             riskRewardRatio, partialProfitTargets, wasPromoted, candleTime, null, LiveStrategy.V7);
    }

    private StrategySignalEvent(SignalType signalType, String symbol, OrderSide side,
                                double entryPrice, double stopPrice, double targetPrice, String reason,
                                TradeTier tier, int quantity, double riskRewardRatio,
                                double[][] partialProfitTargets, boolean wasPromoted,
                                java.time.Instant candleTime,
                                com.topstep.trading.advice.SetupSnapshot snapshot, LiveStrategy strategy) {
        super(EventType.STRATEGY_SIGNAL);
        this.strategy = strategy;
        this.snapshot = snapshot;
        this.candleTime = candleTime;
        this.signalType = Objects.requireNonNull(signalType, "signalType cannot be null");
        this.symbol = Objects.requireNonNull(symbol, "symbol cannot be null");
        this.side = Objects.requireNonNull(side, "side cannot be null");
        this.entryPrice = entryPrice;
        this.stopPrice = stopPrice;
        this.targetPrice = targetPrice;
        this.reason = reason;
        this.tier = tier != null ? tier : TradeTier.TIER_2;
        this.quantity = quantity > 0 ? quantity : 1;
        this.riskRewardRatio = riskRewardRatio > 0 ? riskRewardRatio : tier.getRiskRewardRatio();
        this.partialProfitTargets = partialProfitTargets != null ? partialProfitTargets : tier.getPartialProfitTargets();
        this.wasPromoted = wasPromoted;
    }

    // Original getters
    public SignalType getSignalType() { return signalType; }
    public String getSymbol() { return symbol; }
    public OrderSide getSide() { return side; }
    public double getEntryPrice() { return entryPrice; }
    public double getStopPrice() { return stopPrice; }
    public double getTargetPrice() { return targetPrice; }
    public String getReason() { return reason; }

    // Enhanced getters
    public TradeTier getTier() { return tier; }
    public int getQuantity() { return quantity; }
    public double getRiskRewardRatio() { return riskRewardRatio; }
    public double[][] getPartialProfitTargets() { return partialProfitTargets; }
    public boolean wasPromoted() { return wasPromoted; }
    /** AGENT-05: market time of the producing candle; null when unknown. */
    public java.time.Instant getCandleTime() { return candleTime; }

    /** V7: what the core chain decided, for advisors / ladder / backtest; null when not provided. */
    public com.topstep.trading.advice.SetupSnapshot getSnapshot() { return snapshot; }

    /** The same signal carrying {@code snapshot} (attach it before publishing). */
    public StrategySignalEvent withSnapshot(com.topstep.trading.advice.SetupSnapshot snapshot) {
        return new StrategySignalEvent(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
                tier, quantity, riskRewardRatio, partialProfitTargets, wasPromoted, candleTime, snapshot, strategy);
    }

    /** Which strategy produced this signal; LIVE trades only signals of {@code live.strategy}. */
    public LiveStrategy getStrategy() { return strategy; }

    /** The same signal marked as coming from {@code strategy} (mark it before publishing). */
    public StrategySignalEvent from(LiveStrategy strategy) {
        return new StrategySignalEvent(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
                tier, quantity, riskRewardRatio, partialProfitTargets, wasPromoted, candleTime, snapshot, strategy);
    }

    /** The same signal for another number of contracts. */
    public StrategySignalEvent withQuantity(int quantity) {
        return new StrategySignalEvent(signalType, symbol, side, entryPrice, stopPrice, targetPrice, reason,
                tier, quantity, riskRewardRatio, partialProfitTargets, wasPromoted, candleTime, snapshot, strategy);
    }

    /**
     * Get the risk distance (entry to stop).
     */
    public double getRiskDistance() {
        if (side == OrderSide.BUY) {
            return entryPrice - stopPrice;
        } else {
            return stopPrice - entryPrice;
        }
    }

    /**
     * Get the reward distance (entry to target).
     */
    public double getRewardDistance() {
        if (side == OrderSide.BUY) {
            return targetPrice - entryPrice;
        } else {
            return entryPrice - targetPrice;
        }
    }

    /**
     * Calculate actual R:R from prices.
     */
    public double getActualRR() {
        double risk = getRiskDistance();
        if (risk <= 0) return 0;
        return getRewardDistance() / risk;
    }

    /**
     * Get price at a specific R-multiple.
     */
    public double getPriceAtRMultiple(double rMultiple) {
        double risk = getRiskDistance();
        if (side == OrderSide.BUY) {
            return entryPrice + (risk * rMultiple);
        } else {
            return entryPrice - (risk * rMultiple);
        }
    }

    /**
     * Get breakeven price (entry + some buffer).
     */
    public double getBreakevenPrice() {
        // Add small buffer for commissions/slippage
        double buffer = getRiskDistance() * 0.1;
        if (side == OrderSide.BUY) {
            return entryPrice + buffer;
        } else {
            return entryPrice - buffer;
        }
    }

    @Override
    public String toString() {
        return String.format("StrategySignalEvent{type=%s, symbol='%s', side=%s, entry=%.2f, stop=%.2f, target=%.2f, tier=%s, qty=%d, R:R=1:%.1f, reason='%s'}",
                signalType, symbol, side, entryPrice, stopPrice, targetPrice, tier, quantity, riskRewardRatio, reason);
    }

    public enum SignalType {
        LONG_ENTRY,
        SHORT_ENTRY,
        SCALE_IN,
        SCALE_OUT,
        EXIT,
        PARTIAL_EXIT,    // For partial profit taking
        MOVE_STOP        // For trailing stops
    }
}
