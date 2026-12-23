package com.topstep.trading.orderflow;

import com.topstep.trading.orderflow.TradePrint.Aggressor;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Streams a Databento {@code trades} CSV into a tracker, one row in memory at a time.
 * Columns are found by name, so extra columns are fine. Trades are stamped with
 * {@code ts_recv}, when the data was observable and the order of the file (no look-ahead);
 * {@code ts_event} is used when ts_recv is absent or flagged bad. Unreadable rows throw:
 * an offline study must not run on silently damaged data.
 */
public final class DatabentoTradesCsv implements Closeable {

    static final int F_BAD_TS_RECV = 8;
    static final int F_MAYBE_BAD_BOOK = 4;

    private final BufferedReader in;
    private final Map<String, Integer> columns = new HashMap<>();
    private final String symbol;
    private final Instant dataStart;
    private String instrumentId;
    private TradePrint next;
    private boolean gapBeforeNext;
    private boolean started;
    private long line = 1;

    /**
     * @param symbol    keep rows with this value in the {@code symbol} column; null = the file holds one instrument
     * @param dataStart start of the requested range, so a quiet beginning counts as covered; null = the first trade
     */
    public DatabentoTradesCsv(InputStream csv, String symbol, Instant dataStart) throws IOException {
        this.in = new BufferedReader(new InputStreamReader(csv, StandardCharsets.UTF_8), 1 << 16);
        this.symbol = symbol;
        this.dataStart = dataStart;
        String header = in.readLine();
        if (header == null) throw new IOException("empty trades CSV");
        String[] names = header.trim().split(",");
        for (int i = 0; i < names.length; i++) columns.put(names[i].trim(), i);
        for (String c : new String[]{"ts_event", "instrument_id", "action", "side", "price", "size"}) {
            if (!columns.containsKey(c)) throw new IOException("not a Databento trades CSV: no column " + c);
        }
        if (symbol != null && !columns.containsKey("symbol")) {
            throw new IOException("no symbol column; request the file with map_symbols, or pass symbol = null");
        }
        next = readNext();
    }

    /** Plain or .gz file. For .zst (the Databento default) decompress first or pipe {@code zstd -dc} into the stream constructor. */
    public static DatabentoTradesCsv open(Path file, String symbol, Instant dataStart) throws IOException {
        InputStream raw = Files.newInputStream(file);
        try {
            return new DatabentoTradesCsv(file.toString().endsWith(".gz") ? new GZIPInputStream(raw) : raw, symbol, dataStart);
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    /** Feed every trade stamped at or before {@code asOf}. Call with ascending times, then read the tracker at {@code asOf}. */
    public void advanceTo(Instant asOf, OrderFlowTracker tracker) {
        try {
            while (next != null && !next.time().isAfter(asOf)) {
                if (!started) {
                    tracker.resume(dataStart != null && dataStart.isBefore(next.time()) ? dataStart : next.time());
                    started = true;
                } else if (gapBeforeNext) {
                    tracker.resume(next.time());
                }
                tracker.add(next);
                next = readNext();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private TradePrint readNext() throws IOException {
        gapBeforeNext = false;
        for (String row; (row = in.readLine()) != null; ) {
            line++;
            if (row.isBlank()) continue;
            String[] f = row.split(",", -1);
            try {
                if (symbol != null && !symbol.equals(field(f, "symbol"))) continue;
                int flags = columns.containsKey("flags") ? Integer.parseInt(field(f, "flags")) : 0;
                String id = field(f, "instrument_id");
                if (instrumentId != null && !instrumentId.equals(id)) {
                    if (symbol == null) throw new IOException("line " + line + ": second instrument " + id + "; name the symbol to keep");
                    gapBeforeNext = true;   // continuous contract rolled: prices are not comparable
                }
                instrumentId = id;
                gapBeforeNext |= (flags & F_MAYBE_BAD_BOOK) != 0;
                double price = price(field(f, "price"));
                if (!field(f, "action").equals("T") || Double.isNaN(price)) continue;
                boolean recv = columns.containsKey("ts_recv") && (flags & F_BAD_TS_RECV) == 0;
                return new TradePrint(time(field(f, recv ? "ts_recv" : "ts_event")), price,
                        Long.parseLong(field(f, "size")), side(field(f, "side")));
            } catch (RuntimeException e) {
                throw new IOException("line " + line + " is not a valid trade: " + Arrays.toString(f), e);
            }
        }
        return null;
    }

    private String field(String[] f, String column) { return f[columns.get(column)].trim(); }

    /** A = a seller hit the bid, B = a buyer lifted the offer, N = not specified. */
    private static Aggressor side(String s) {
        return switch (s) {
            case "A" -> Aggressor.SELL;
            case "B" -> Aggressor.BUY;
            case "N" -> Aggressor.UNKNOWN;
            default -> throw new IllegalArgumentException("side " + s);
        };
    }

    /** Fixed point (1 = 1e-9) by default, decimal with pretty_px. NaN when undefined. */
    static double price(String s) {
        if (s.isEmpty()) return Double.NaN;
        if (s.contains(".")) return Double.parseDouble(s);
        long raw = Long.parseLong(s);
        if (raw == Long.MAX_VALUE) return Double.NaN;
        if (raw != 0 && Math.abs(raw) < 1_000_000) throw new IllegalArgumentException("price " + s + " is neither fixed point nor decimal");
        return raw / 1e9;
    }

    /** Nanoseconds since the epoch by default, ISO-8601 with pretty_ts. */
    static Instant time(String s) {
        return s.indexOf('-') > 0 ? Instant.parse(s) : Instant.ofEpochSecond(0, Long.parseLong(s));
    }

    @Override
    public void close() throws IOException { in.close(); }
}
