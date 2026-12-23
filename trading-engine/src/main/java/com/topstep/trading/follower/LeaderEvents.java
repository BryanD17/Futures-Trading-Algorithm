package com.topstep.trading.follower;

import java.time.Instant;
import java.util.Map;

/**
 * What the leader (the engine on the owner's Topstep account) tells a follower. Every method returns at once
 * (except {@link #shutdown()}) and never throws. Call them only for things the leader's broker has confirmed.
 */
public interface LeaderEvents {

    /**
     * Contracts were added to the leader's position by a fill.
     *
     * @param quantity  contracts of THIS fill
     * @param leaderNet the leader's whole open size after it (positive number)
     * @param stop      the leader's working stop
     * @param target    the leader's NEAREST take-profit (the follower leaves completely at the first one)
     * @param filledAt  when it filled
     */
    default void onFill(String symbol, boolean isLong, int quantity, int leaderNet, double price,
                        double stop, double target, Instant filledAt) {}

    default void onStopChanged(String symbol, double stop) {}

    default void onTargetChanged(String symbol, double target) {}

    /** Part of the leader's position was closed. */
    default void onReduced(String symbol, int leaderNet) {}

    /** The leader is flat in this symbol. */
    default void onClosed(String symbol, String reason) {}

    /** The leader flattens everything. */
    default void onFlattenAll(String reason) {}

    /** Flatten everything and copy nothing until {@link #onKillSwitchReset()}. */
    default void onKillSwitch(String reason) {}

    default void onKillSwitchReset() {}

    /** Last traded price; only used to notice that the market ran away from the leader's fill. */
    default void onPrice(String symbol, double price, Instant at) {}

    /**
     * Once per engine start, after the leader reconciled with its broker: signed open size per symbol
     * (empty = flat). Nothing is copied before this call.
     */
    default void onLeaderSynced(Map<String, Integer> signedPositions) {}

    /**
     * Stop copying. Waits up to 20 s for exits that are already under way; other open positions keep their
     * stop and target at the broker.
     */
    default void shutdown() {}

    LeaderEvents NONE = new LeaderEvents() {};
}
