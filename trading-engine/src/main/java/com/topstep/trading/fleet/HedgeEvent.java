package com.topstep.trading.fleet;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/** V8 spec section 6: one line of the hedge interlock's timeline. */
public record HedgeEvent(Instant at, Kind kind, String account, String otherAccount, String root, String side, String text) {

    public enum Kind { HEDGE_BLOCK, HEDGE_DETECTED, SAME_SIDE, STALE, AUTO_FLATTEN, ACK }

    public Map<String, Object> toApiMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("at", at.toString());
        m.put("kind", kind.name());
        m.put("account", account);
        m.put("otherAccount", otherAccount);
        m.put("root", root);
        m.put("side", side);
        m.put("text", text);
        return m;
    }
}
