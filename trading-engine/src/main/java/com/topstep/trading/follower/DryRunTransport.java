package com.topstep.trading.follower;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * {@code follower.dryRun=true}: opens no connection. Logs every order with the account masked, and answers
 * like an account that fills at once, so the rest of the follower runs as it would for real.
 */
final class DryRunTransport implements Transport {

    private static final Logger log = LoggerFactory.getLogger(DryRunTransport.class);

    private final String label;
    private final Map<String, Integer> net = new TreeMap<>();
    private final Set<Integer> working = new TreeSet<>();
    private int nextId = 1;

    DryRunTransport(String label) { this.label = label; }

    @Override
    public Reply send(String method, String path, String body) {
        ObjectNode out = JSON.createObjectNode().put("success", true);
        if (body == null) {
            ArrayNode data = out.putArray("data");
            if (path.endsWith("/positions")) {
                net.forEach((i, n) -> data.addObject().put("instrument", i).put("netPos", n));
            } else {
                working.forEach(id -> data.addObject().put("id", id));
            }
            return new Reply(Outcome.OK, out, "dry run");
        }
        log.info("[FOLLOWER DRY RUN {}] NOT SENT: {} {} {}", label, method, masked(path), body);
        try {
            JsonNode in = JSON.readTree(body);
            if (path.endsWith("/orders/place")) {
                int qty = in.path("qty").asInt() * ("buy".equals(in.path("action").asText()) ? 1 : -1);
                net.merge(in.path("instrument").asText(), qty, Integer::sum);
                ObjectNode r = out.putObject("response").put("orderId", nextId++);
                working.add(nextId);
                r.put("oso1Id", nextId++);
                working.add(nextId);
                r.put("oso2Id", nextId++);
            } else if (path.endsWith("/positions/close")) {
                net.remove(in.path("instrument").asText());
                working.clear();
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("own payload is not JSON", e);
        }
        return new Reply(Outcome.OK, out, "dry run");
    }

    static String masked(String path) { return path.replaceFirst("/accounts/[^/]+", "/accounts/****"); }
}
