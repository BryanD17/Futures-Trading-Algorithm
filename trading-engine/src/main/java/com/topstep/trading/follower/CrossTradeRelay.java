package com.topstep.trading.follower;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * CrossTrade's Tradovate REST API for one account
 * (<a href="https://crosstrade.io/docs/api/tradovate/overview">docs</a>, read 2026-12-22). The docs name the
 * fields used here but print no sample of the two reads, so reads are strict: an answer that does not look
 * exactly as expected is "unknown" (null), never "flat".
 */
final class CrossTradeRelay {

    /** Tradovate {@code MNQZ6}, NinjaTrader {@code MNQ 12-26}, continuous {@code MNQ1!}. */
    private static final Pattern CONTRACT = Pattern.compile("([A-Z0-9]{2,3}?)(?:[FGHJKMNQUVXZ]\\d{1,2}| \\d\\d-\\d\\d|1!)");

    /** Ids are null when the relay did not return them. */
    record Placed(Transport.Outcome outcome, String entryId, String targetId, String stopId, String note) {}

    /** Open positions by root symbol; signed, never 0. */
    record Positions(Map<String, Integer> net, Map<String, String> instruments) {
        int of(String symbol) { return net.getOrDefault(symbol, 0); }

        int gross() { return net.values().stream().mapToInt(Math::abs).sum(); }
    }

    private final Transport transport;
    private final String path;

    CrossTradeRelay(Transport transport, String account) {
        this.transport = transport;
        this.path = "/v1/api/tv/accounts/" + URLEncoder.encode(account, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Market order with its stop and target attached as one broker-side bracket. NOT safe to repeat. */
    Placed place(String symbol, boolean buy, int qty, double stop, double target, double tick, String tag)
            throws InterruptedException {
        ObjectNode b = Transport.JSON.createObjectNode().put("instrument", symbol + "1!").put("action", buy ? "buy" : "sell")
                .put("qty", qty).put("orderType", "market").put("tif", "day")
                .put("takeProfit", price(target, tick)).put("stopLoss", price(stop, tick)).put("orderId", tag);
        Transport.Reply r = transport.send("POST", path + "/orders/place", b.toString());
        JsonNode x = r.body().path("response");
        // Documented: orderId = entry, oso1Id = take-profit, oso2Id = stop.
        return new Placed(r.outcome(), id(x, "orderId"), id(x, "oso1Id"), id(x, "oso2Id"), describe(r));
    }

    /** Close the whole position in one contract. Safe to repeat. */
    String close(String instrument) throws InterruptedException {
        return describe(transport.send("POST", path + "/positions/close",
                Transport.JSON.createObjectNode().put("instrument", instrument).toString()));
    }

    /** Null = unknown. */
    Positions positions() throws InterruptedException {
        JsonNode rows = rows("/positions", "positions");
        if (rows == null) return null;
        Map<String, Integer> net = new TreeMap<>();
        Map<String, String> names = new TreeMap<>();
        for (JsonNode row : rows) {
            JsonNode n = row.path("netPos");
            if (!n.isIntegralNumber()) return null;
            if (n.asInt() == 0) continue;
            String name = row.path("instrument").asText("");
            Matcher m = CONTRACT.matcher(name);
            // Two months of one root cannot be told apart by a single number: unknown.
            if (!m.matches() || net.put(m.group(1), n.asInt()) != null) return null;
            names.put(m.group(1), name);
        }
        return new Positions(net, names);
    }

    /** Ids of the working orders; null = unknown. */
    Set<String> workingOrders() throws InterruptedException {
        JsonNode rows = rows("/orders", "orders");
        if (rows == null) return null;
        Set<String> ids = new HashSet<>();
        for (JsonNode row : rows) {
            String id = id(row, "id") != null ? id(row, "id") : id(row, "orderId");
            if (id == null) return null;
            ids.add(id);
        }
        return ids;
    }

    /** Move a working order to an absolute price. Safe to repeat. */
    Transport.Reply change(String orderId, String field, double price, double tick) throws InterruptedException {
        return transport.send("PUT", path + "/orders/" + orderId + "/change",
                Transport.JSON.createObjectNode().put(field, price(price, tick)).toString());
    }

    void cancel(String orderId) throws InterruptedException {
        transport.send("POST", path + "/orders/" + orderId + "/cancel", "{}");
    }

    private JsonNode rows(String what, String nested) throws InterruptedException {
        Transport.Reply r = transport.send("GET", path + what, null);
        if (!r.ok()) return null;
        JsonNode d = r.body().path("data");
        if (d.path(nested).isArray()) d = d.path(nested);
        return d.isArray() ? d : null;
    }

    private static String id(JsonNode n, String field) {
        JsonNode v = n.path(field);
        String s = v.isIntegralNumber() || v.isTextual() ? v.asText() : "";
        return s.matches("\\d+") ? s : null;
    }

    /** Rounded to the tick. A double, because Jackson may write a BigDecimal as 2.004E+4. */
    private static double price(double p, double tick) {
        BigDecimal t = BigDecimal.valueOf(tick);
        return BigDecimal.valueOf(p).divide(t, 0, RoundingMode.HALF_UP).multiply(t).doubleValue();
    }

    /** Outcome for the log. Only error codes such as {@code unknown_account}: free text could name the account. */
    private static String describe(Transport.Reply r) {
        if (r.ok()) return "ok";
        StringBuilder out = new StringBuilder(r.note());
        for (String field : List.of("error", "code", "errorCode")) {
            for (JsonNode v : r.body().findValues(field)) {
                if (v.asText().matches("[a-z]+(_[a-z]+)+")) out.append(' ').append(v.asText());
            }
        }
        return out.toString();
    }
}
