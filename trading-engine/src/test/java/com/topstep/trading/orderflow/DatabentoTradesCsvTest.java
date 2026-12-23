package com.topstep.trading.orderflow;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Hand-written rows in the documented column layout; not market data. */
class DatabentoTradesCsvTest {
    private static final String HEADER = "ts_recv,ts_event,rtype,publisher_id,instrument_id,action,side,depth,price,size,flags,ts_in_delta,sequence";
    private static final Instant T0 = Instant.parse("2026-09-28T14:00:00Z");
    private final OrderFlowTracker tracker = new OrderFlowTracker(1000);

    private static InputStream csv(String header, String... rows) {
        return new ByteArrayInputStream((header + "\n" + String.join("\n", rows) + "\n").getBytes());
    }

    private static String ns(long millisAfterT0) { return String.valueOf((T0.toEpochMilli() + millisAfterT0) * 1_000_000); }

    private static String row(long recv, long event, String id, String side, String price, int size, int flags) {
        return ns(recv) + "," + ns(event) + ",0,1," + id + ",T," + side + ",0," + price + "," + size + "," + flags + ",1000,1";
    }

    private OrderFlowSnapshot at(long millis) {
        return tracker.read(T0.plusMillis(millis), Duration.ofSeconds(60), true, 25000, 24000).orElseThrow();
    }

    @Test
    void mapsSidesAndStreamsOnlyUpToTheAskedTimeByReceiveTime() throws IOException {
        try (var in = new DatabentoTradesCsv(csv(HEADER,
                row(1000, 999, "7", "B", "25000250000000", 5, 0),
                row(2000, 1999, "7", "A", "25000000000000", 3, 0),
                row(2500, 2499, "7", "N", "25000000000000", 2, 0),
                row(2600, 2599, "7", "B", "9223372036854775807", 9, 0),    // undefined price
                row(3001, 2999, "7", "B", "25000000000000", 100, 0)),      // happened before 3000, known after
                null, T0.minusSeconds(3600))) {
            in.advanceTo(T0.plusMillis(3000), tracker);
            assertThat(at(3000).delta()).isEqualTo(2);
            assertThat(at(3000).volume()).isEqualTo(10);
            in.advanceTo(T0.plusMillis(3001), tracker);
            assertThat(at(3001).volume()).isEqualTo(110);
        }
    }

    @Test
    void readsPrettyPricesTimesAndTheSymbolColumn() throws IOException {
        String r = "2026-09-28T14:00:01.000000001Z,2026-09-28T14:00:01.000000000Z,0,1,%s,T,B,0,25000.250000000,%d,0,1,1,%s";
        try (var in = new DatabentoTradesCsv(csv(HEADER + ",symbol",
                String.format(r, "7", 5, "MNQ.c.0"), String.format(r, "8", 50, "MES.c.0")), "MNQ.c.0", T0.minusSeconds(3600))) {
            in.advanceTo(T0.plusSeconds(2), tracker);
        }
        assertThat(at(2000).volume()).isEqualTo(5);
        assertThat(DatabentoTradesCsv.price("25000250000000")).isEqualTo(25000.25);
    }

    @Test
    void contractRollAndChannelGapMakeTheDataIncomplete() throws IOException {
        for (String second : new String[]{row(2000, 2000, "8", "B", "25100000000000", 1, 0), row(2000, 2000, "7", "B", "25000000000000", 1, 4)}) {
            try (var in = new DatabentoTradesCsv(csv(HEADER + ",symbol",
                    row(1000, 1000, "7", "B", "25000000000000", 1, 0) + ",MNQ.c.0", second + ",MNQ.c.0"), "MNQ.c.0", T0.minusSeconds(3600))) {
                in.advanceTo(T0.plusMillis(1500), tracker);
                assertThat(at(1500).volume()).isEqualTo(1);
                in.advanceTo(T0.plusMillis(2500), tracker);
                assertThat(tracker.read(T0.plusMillis(2500), Duration.ofSeconds(60), true, 1, 0)).isEmpty();
            }
        }
    }

    @Test
    void damagedInputFailsLoudly() {
        assertThatThrownBy(() -> new DatabentoTradesCsv(csv("a,b"), null, null)).hasMessageContaining("no column");
        assertThatThrownBy(() -> new DatabentoTradesCsv(csv(HEADER, "1,2,3"), null, null)).hasMessageContaining("line 2");
        assertThatThrownBy(() -> new DatabentoTradesCsv(csv(HEADER, row(1, 1, "7", "X", "25000000000000", 1, 0)), null, null))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> new DatabentoTradesCsv(csv(HEADER, row(1, 1, "7", "B", "25000", 1, 0)), null, null))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> {
            var in = new DatabentoTradesCsv(csv(HEADER, row(1, 1, "7", "B", "25000000000000", 1, 0),
                    row(2, 2, "8", "B", "25000000000000", 1, 0)), null, null);
            in.advanceTo(T0.plusSeconds(1), tracker);
        }).hasMessageContaining("second instrument");
    }
}
