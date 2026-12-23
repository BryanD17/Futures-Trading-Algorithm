package com.topstep.trading.follower;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** Remembers which positions the follower itself opened, so a restart can tell them from the owner's. */
final class MirrorStore {

    /** One copied fill and the ids of its bracket. */
    static final class Lot {
        final int qty;
        final String stopId;
        final String targetId;
        double stop;
        double target;

        Lot(int qty, String stopId, String targetId, double stop, double target) {
            this.qty = qty;
            this.stopId = stopId;
            this.targetId = targetId;
            this.stop = stop;
            this.target = target;
        }
    }

    /** @param side +1 long, -1 short */
    record Owned(String symbol, int side, List<Lot> lots) {}

    /** Null = remember nothing (dry run). */
    private final Path file;

    /** The file name holds a hash, not the account name. */
    MirrorStore(Path dir, String account) {
        this.file = dir == null ? null : dir.resolve("follower-" + hash(account) + ".json");
    }

    List<Owned> load() throws IOException {
        List<Owned> out = new ArrayList<>();
        if (file == null || !Files.exists(file)) return out;
        JsonNode root = Transport.JSON.readTree(Files.readString(file));
        if (root == null || !root.isArray()) throw new IOException("not a position list");
        for (JsonNode n : root) {
            int side = n.path("side").asInt();
            String symbol = n.path("symbol").asText("");
            if (Math.abs(side) != 1 || symbol.isEmpty()) throw new IOException("bad entry");
            List<Lot> lots = new ArrayList<>();
            for (JsonNode l : n.path("lots")) {
                lots.add(new Lot(l.path("qty").asInt(), l.path("stopId").asText(), l.path("targetId").asText(),
                        l.path("stop").asDouble(), l.path("target").asDouble()));
            }
            out.add(new Owned(symbol, side, lots));
        }
        return out;
    }

    void save(List<Owned> owned) throws IOException {
        if (file == null) return;
        ArrayNode root = Transport.JSON.createArrayNode();
        for (Owned o : owned) {
            ObjectNode n = root.addObject().put("symbol", o.symbol()).put("side", o.side());
            ArrayNode lots = n.putArray("lots");
            for (Lot l : o.lots()) {
                lots.addObject().put("qty", l.qty).put("stopId", l.stopId).put("targetId", l.targetId)
                        .put("stop", l.stop).put("target", l.target);
            }
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, root.toString());
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    private static String hash(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
