package com.topstep.trading.backtest.v7;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** File formats, timestamps, bad rows and contract rolls. */
class BarDataTest {

    @TempDir Path dir;

    private static final String HEAD = "ts_event,rtype,publisher_id,instrument_id,open,high,low,close,volume,symbol\n";

    private Path file(String name, String text) throws IOException { return Files.writeString(dir.resolve(name), text); }

    static BarFiles.Raw bar(String utc, String contract, double px, long vol) {
        return new BarFiles.Raw(Instant.parse(utc).getEpochSecond(), contract, px, px + 1, px - 1, px, vol);
    }

    @Test
    void rawAndPrettyDatabentoRowsAreTheSameBar() throws IOException {
        // 1790697600 s = 2026-09-29T16:00:00Z; ts_event is the START of the minute = the engine's bar stamp
        Path raw = file("raw.csv", HEAD + "1790697600000000000,33,1,42,30500250000000,30510000000000,30490000000000,30505500000000,120,MNQ.v.0\n");
        Path pretty = file("pretty.csv", HEAD + "2026-09-29T16:00:00.000000000Z,33,1,42,30500.250000000,30510.000000000,30490.000000000,30505.500000000,120,MNQ.v.0\n");
        BarFiles.Raw expected = new BarFiles.Raw(Instant.parse("2026-09-29T16:00:00Z").getEpochSecond(), "42", 30500.25, 30510, 30490, 30505.5, 120);
        assertThat(BarFiles.load(raw, "MNQ")).containsExactly(expected);
        assertThat(BarFiles.load(pretty, "MNQ")).containsExactly(expected);
    }

    @Test
    void otherProductsAndSpreadsAreIgnoredAndDatedSymbolsNameTheContract() throws IOException {
        String row = ",33,1,7,100000000000,101000000000,99000000000,100000000000,5,";
        Path f = file("mix.csv", HEAD + "1790697600000000000" + row + "MNQZ6\n" + "1790697600000000000" + row + "MNQZ6-MNQH7\n"
                + "1790697600000000000" + row + "MES.v.0\n" + "1790697600000000000" + row + "NQZ6\n");
        assertThat(BarFiles.load(f, "MNQ")).extracting(BarFiles.Raw::contract).containsExactly("MNQZ6");
    }

    @Test
    void ambiguousInputIsRefused() throws IOException {
        Path noZone = file("a.csv", HEAD + "2026-09-29 16:00:00,33,1,42,1.0,1.0,1.0,1.0,1,MNQ.v.0\n");
        Path hourly = file("b.csv", HEAD + "1790697600000000000,34,1,42,1.0,1.0,1.0,1.0,1,MNQ.v.0\n");
        assertThatThrownBy(() -> BarFiles.load(noZone, "MNQ")).hasMessageContaining("line 2");
        assertThatThrownBy(() -> BarFiles.load(hourly, "MNQ")).hasMessageContaining("rtype 34");
        assertThatThrownBy(() -> BarFiles.load(file("c.csv.zst", "x"), "MNQ")).hasMessageContaining("zstd -d");
    }

    @Test
    void repoCsvAndTapeJsonGiveTheSameSeries() throws IOException {
        Path json = Path.of("src/test/resources/tape/real_MNQ_1m.json");
        Path csv = Path.of("../parity/bars_mnq_1m.csv");
        BarSeries a = BarSeries.build("MNQ", BarFiles.load(json, "MNQ"));
        BarSeries b = BarSeries.build("MNQ", BarFiles.load(csv, "MNQ"));
        // the JSON's last row is a partial bar stamped off the minute and is rejected, so one row may differ
        assertThat(java.util.Arrays.copyOf(b.ts, a.n)).isEqualTo(a.ts);
        assertThat(java.util.Arrays.copyOf(b.close, a.n)).isEqualTo(a.close);
    }

    @Test
    void aFolderHoldingBothSymbolsIsNotMixedUp() throws IOException {
        Path tape = Path.of("src/test/resources/tape");
        assertThat(BarFiles.load(tape, "MES")).isEqualTo(BarFiles.load(tape.resolve("real_MES_1m.json"), "MES"));
    }

    @Test
    void badRowsAreCountedNotTraded() {
        BarSeries s = BarSeries.build("MNQ", List.of(
                bar("2026-09-22T14:02:00Z", "", 100, 5), bar("2026-09-22T14:00:00Z", "", 100, 5),
                bar("2026-09-22T14:00:00Z", "", 100, 5), bar("2026-09-22T14:02:00Z", "", 101, 9),
                bar("2026-09-22T14:03:00Z", "", 100.1, 5), bar("2026-09-22T14:03:30Z", "", 100, 5),
                bar("2026-09-22T14:04:00Z", "", Double.NaN, 5), bar("2026-09-22T14:05:00Z", "", 100, 0)));
        assertThat(s.n).isEqualTo(3);
        assertThat(s.close[1]).as("conflicting duplicate: the row with more volume wins").isEqualTo(101);
        assertThat(s.quality.get("out of order (sorted)")).isEqualTo("1");
        assertThat(s.quality.get("duplicates identical / conflicting")).isEqualTo("1 / 1");
        assertThat(s.quality.get("zero-volume bars (kept)")).isEqualTo("1");
        assertThat(s.quality.get("rejected rows")).contains("not on a minute=1", "price off the tick grid=1", "missing or non-positive price=1");
    }

    @Test
    void sessionBoundariesFollowNewYorkTimeInSummerAndWinter() {
        BarSeries s = BarSeries.build("MNQ", List.of(
                bar("2026-07-15T19:44:00Z", "1", 100, 1), bar("2026-07-15T19:45:00Z", "1", 100, 1), bar("2026-07-15T22:00:00Z", "1", 100, 1),
                bar("2026-12-15T20:44:00Z", "1", 100, 1), bar("2026-12-15T20:45:00Z", "1", 100, 1), bar("2026-12-15T23:00:00Z", "1", 100, 1)));
        assertThat(s.blocked).containsExactly(false, true, false, false, true, false);
        assertThat(s.day[2]).isEqualTo(s.day[1] + 1);
        assertThat(s.day[5]).isEqualTo(s.day[4] + 1);
    }

    @Test
    void aContinuousFileRollsWhereTheInstrumentIdChanges() {
        BarSeries s = BarSeries.build("MNQ", List.of(bar("2026-12-14T15:00:00Z", "1", 100, 5), bar("2026-12-14T15:01:00Z", "1", 100, 5),
                bar("2026-12-14T15:02:00Z", "2", 350, 5), bar("2026-12-14T15:03:00Z", "2", 351, 5)));
        assertThat(s.seg).containsExactly(0, 0, 1, 1);
        assertThat(s.sessionEnd).containsExactly(false, true, false, true);
        assertThat(s.open[2]).as("traded prices stay real").isEqualTo(350);
        assertThat(s.candle(1, s.shift(0, 1)).getClose()).as("history on the new contract's scale").isEqualTo(350);
    }

    @Test
    void aMultiContractFileRollsTheDayAfterVolumeMovedAndMeasuresTheGapOnSharedMinutes() {
        List<BarFiles.Raw> r = new ArrayList<>();
        long[][] volume = {{90, 10}, {40, 60}, {10, 90}, {95, 5}}; // day 2 flips, day 4 flips back
        for (int d = 0; d < 4; d++) {
            for (int m = 0; m < 3; m++) {
                String t = "2026-12-" + (14 + d) + "T15:0" + m + ":00Z";
                r.add(bar(t, "MNQH7", 350 + d, volume[d][1]));
                r.add(bar(t, "MNQZ6", 100 + d, volume[d][0]));
            }
        }
        BarSeries s = BarSeries.build("MNQ", r);
        assertThat(s.contracts).containsExactly("MNQZ6", "MNQH7");
        assertThat(s.n).isEqualTo(12);
        assertThat(s.seg).as("day 2 still trades the old contract; no roll back on day 4")
                .containsExactly(0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 1, 1);
        assertThat(s.shift(0, 1)).isEqualTo(250);
    }

    @Test
    void longHistoryWithoutContractNamesIsRefused() {
        assertThatThrownBy(() -> BarSeries.build("MNQ", List.of(bar("2026-01-05T15:00:00Z", "", 100, 1), bar("2026-06-01T15:00:00Z", "", 200, 1))))
                .hasMessageContaining("roll gaps cannot be told");
    }
}
