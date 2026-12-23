package com.topstep.trading.follower;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/** A relay and broker on 127.0.0.1 that fills market orders at once. */
final class FakeRelay implements AutoCloseable {

    /** What the next calls do. */
    volatile boolean down;                   // every call answers 502
    volatile boolean acceptEntryThenHang;    // the order is filled, the answer comes too late
    volatile long lateFillMs;                // with acceptEntryThenHang: filled only after this delay
    volatile boolean refuseEntries;
    volatile boolean rejectAfterAccept;
    volatile boolean withoutStop;
    volatile boolean leaveOrdersAfterClose;
    volatile boolean oddPositions;
    volatile long entryDelayMs;
    volatile String downAccount;             // calls for this account answer 502

    final List<String> calls = new CopyOnWriteArrayList<>();
    final List<JsonNode> entries = new CopyOnWriteArrayList<>();
    final List<String> auth = new CopyOnWriteArrayList<>();
    /** One book per account; {@code net} and {@code working} are the first account's, for the tests with one. */
    private record Book(Map<String, Integer> net, Map<Integer, ObjectNode> working) {}

    private final Map<String, Book> books = new TreeMap<>();
    private final Map<String, Integer> net = book("FAKE-ACCOUNT-1").net();
    private final Map<Integer, ObjectNode> working = book("FAKE-ACCOUNT-1").working();
    private int ids = 100;
    private final HttpServer server;

    FakeRelay() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
    }

    String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }

    private synchronized Book book(String account) { return books.computeIfAbsent(account, a -> new Book(new TreeMap<>(), new TreeMap<>())); }

    synchronized int net(String contract) { return net.getOrDefault(contract, 0); }

    synchronized int net(String account, String contract) { return book(account).net().getOrDefault(contract, 0); }

    synchronized void setNet(String contract, int n) { net.put(contract, n); }

    synchronized List<Double> workingStops() { return prices("stopPrice"); }

    synchronized List<Double> workingTargets() { return prices("limitPrice"); }

    /** The broker's own bracket closes the position. */
    synchronized void bracketFills() {
        net.clear();
        working.clear();
    }

    long count(String suffix) { return calls.stream().filter(c -> c.endsWith(suffix)).count(); }

    private List<Double> prices(String field) {
        return working.values().stream().filter(o -> o.has(field)).map(o -> o.get(field).asDouble()).collect(Collectors.toList());
    }

    private void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        String call = x.getRequestMethod() + " " + path;
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        calls.add(call);
        auth.add(String.valueOf(x.getRequestHeaders().getFirst("Authorization")));
        String account = path.replaceAll(".*/accounts/([^/]+).*", "$1");
        Book b = book(account);
        if (down || account.equals(downAccount)) {
            answer(x, 502, "{\"success\":false,\"error\":\"tradovate_unavailable\"}");
            return;
        }
        ObjectNode out = Transport.JSON.createObjectNode().put("success", true);
        if (path.endsWith("/positions")) {
            if (oddPositions) {
                answer(x, 200, "{\"success\":true,\"data\":[{\"symbol\":\"MNQZ6\",\"size\":2}]}");
                return;
            }
            ArrayNode data = out.putArray("data");
            synchronized (this) {
                b.net().forEach((i, n) -> data.addObject().put("instrument", i).put("netPos", n));
            }
        } else if (path.endsWith("/orders")) {
            ArrayNode data = out.putArray("data");
            synchronized (this) {
                b.working().keySet().forEach(id -> data.addObject().put("id", id));
            }
        } else if (path.endsWith("/orders/place")) {
            JsonNode in = Transport.JSON.readTree(body);
            entries.add(in);
            if (refuseEntries) {
                answer(x, 400, "{\"success\":false,\"error\":\"tradovate_rejected\"}");
                return;
            }
            pause(entryDelayMs);
            if (acceptEntryThenHang) {
                pause(lateFillMs);
                fill(b, in);
                pause(1500);
            }
            ObjectNode r = rejectAfterAccept ? Transport.JSON.createObjectNode().put("orderId", 1).put("oso1Id", 2).put("oso2Id", 3)
                    : acceptEntryThenHang ? Transport.JSON.createObjectNode() : fill(b, in);
            out.set("response", r);
        } else if (path.endsWith("/positions/close")) {
            synchronized (this) {
                b.net().clear();
                if (!leaveOrdersAfterClose) b.working().clear();
            }
        } else if (path.endsWith("/change")) {
            JsonNode in = Transport.JSON.readTree(body);
            synchronized (this) {
                in.fields().forEachRemaining(e -> b.working().get(orderId(path)).set(e.getKey(), e.getValue()));
            }
        } else if (path.endsWith("/cancel")) {
            synchronized (this) {
                b.working().remove(orderId(path));
            }
        }
        answer(x, 200, out.toString());
    }

    private synchronized ObjectNode fill(Book b, JsonNode in) {
        int qty = in.path("qty").asInt() * ("buy".equals(in.path("action").asText()) ? 1 : -1);
        b.net().merge(in.path("instrument").asText().replace("1!", "Z6"), qty, Integer::sum);
        ObjectNode r = Transport.JSON.createObjectNode().put("orderId", ids++).put("oso1Id", ids).put("oso2Id", ids + 1);
        b.working().put(ids++, Transport.JSON.createObjectNode().put("limitPrice", in.path("takeProfit").asDouble()));
        if (!withoutStop) {
            b.working().put(ids, Transport.JSON.createObjectNode().put("stopPrice", in.path("stopLoss").asDouble()));
        }
        ids++;
        return r;
    }

    private static int orderId(String path) { return Integer.parseInt(path.replaceAll(".*/orders/(\\d+)/.*", "$1")); }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void answer(HttpExchange x, int status, String body) {
        try (x) {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            x.sendResponseHeaders(status, b.length);
            x.getResponseBody().write(b);
        } catch (IOException e) {
            // the client gave up waiting: that is what the timeout tests are about
        }
    }

    @Override
    public void close() { server.stop(0); }
}
