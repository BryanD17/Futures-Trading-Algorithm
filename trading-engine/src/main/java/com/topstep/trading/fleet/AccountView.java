package com.topstep.trading.fleet;

import com.topstep.trading.risk.PhaseTracker;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * V8 spec section 6: one account as {@code GET /api/accounts} returns it. Built by {@link Fleet#view}; serialised with
 * {@link #toApiMap()} so the JSON names are exactly the ones of the spec.
 */
public record AccountView(String key, String id, String displayName, StrategyKind strategy, String mode, PhaseTracker.Phase phase,
                          PayoutPath path, AccountClass accountClass, boolean enabled, boolean paused, double balance, double phaseProfit,
                          double todayPnl, double openPnl, double mllFloor, double roomToMll, Double dayLossRoom, Double dayWinRoom,
                          PositionView position, int workingOrders, Status status, PayoutTracker.Snapshot payout, Decision lastDecision,
                          Instant computedAt, Double handToday, int handTradesToday, Instant syncedAt) {

    public enum Status { TRADING, FLAT, DAY_ENDED_WIN, DAY_ENDED_LOSS, PHASE_DONE, BLOWN, PAUSED, DISABLED }

    public record PositionView(String symbol, Side side, int qty, double avgPrice, Instant since) {
        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", symbol);
            m.put("side", side.name());
            m.put("qty", qty);
            m.put("avgPrice", avgPrice);
            m.put("since", since == null ? null : since.toString());
            return m;
        }
    }

    public record Decision(Instant at, String text) {
        public Map<String, Object> toApiMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", at == null ? null : at.toString());
            m.put("text", text);
            return m;
        }
    }

    public Map<String, Object> toApiMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        m.put("id", id);
        m.put("displayName", displayName);
        m.put("strategy", strategy.name());
        m.put("mode", mode);
        m.put("phase", phase.name());
        m.put("path", path.name());
        m.put("accountClass", accountClass.name());
        m.put("enabled", enabled);
        m.put("paused", paused);
        m.put("balance", finite(balance));
        m.put("phaseProfit", phaseProfit);
        m.put("todayPnl", todayPnl);
        m.put("openPnl", openPnl);
        m.put("mllFloor", mllFloor);
        m.put("roomToMll", roomToMll);
        m.put("dayLossRoom", dayLossRoom == null || dayLossRoom.isInfinite() ? null : dayLossRoom);
        m.put("dayWinRoom", dayWinRoom == null || dayWinRoom.isInfinite() ? null : dayWinRoom);
        m.put("position", position == null ? null : position.toApiMap());
        m.put("workingOrders", workingOrders);
        m.put("status", status.name());
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("winningDays", payout.winningDays());
        p.put("tradedDays", payout.tradedDays());
        p.put("bestDay", payout.bestDay());
        p.put("netSinceReset", payout.netSinceReset());
        p.put("consistencyPct", payout.consistencyPct());
        p.put("eligible", payout.eligible());
        p.put("maxRequest", payout.maxRequest());
        p.put("daysNeeded", payout.daysNeeded());
        p.put("path", payout.path().name());
        p.put("mllLocked", payout.mllLocked());
        p.put("lastPayoutAt", payout.lastPayoutAt() == null ? null : payout.lastPayoutAt().toString());
        p.put("note", payout.note());
        m.put("payout", p);
        m.put("lastDecision", lastDecision == null ? null : lastDecision.toApiMap());
        m.put("computedAt", computedAt.toString());
        m.put("gross", syncedAt == null);
        m.put("handToday", handToday);
        m.put("handTradesToday", handTradesToday);
        m.put("syncedAt", syncedAt == null ? null : syncedAt.toString());
        return m;
    }

    private static Double finite(double d) { return Double.isFinite(d) ? d : null; }
}
