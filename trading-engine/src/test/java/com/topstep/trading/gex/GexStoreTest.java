package com.topstep.trading.gex;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class GexStoreTest {
    static final String HEADER = "asOf,underlying,spot,futuresPrice,netGex,callWall,putWall,flip\n";
    private static final Instant T = Instant.parse("2026-12-22T14:00:00Z");

    @TempDir Path dir;

    @Test
    void readsTheJsonTheToolWrites() throws IOException {
        Path f = dir.resolve("gex_levels.json");
        Files.writeString(f, """
                {"version": 1, "createdAt": "2026-12-22T14:00:05Z", "snapshots": [
                  {"asOf": "2026-12-22T14:00:00Z", "underlying": "NDX", "spot": 20000.0, "futuresPrice": 20200.0,
                   "netGex": 2.5e9, "callWall": 20100.0, "putWall": 19500.0, "flip": null, "source": "flashalpha",
                   "future": "MNQ", "ratio": 1.01, "futuresLevels": {"callWall": 20301.0, "putWall": 19695.0, "flip": null}},
                  {"asOf": "2026-12-22T14:00:00Z", "underlying": "SPX", "spot": 6000, "futuresPrice": 6060, "netGex": -1}]}
                """);
        GexStore store = new GexStore(f);
        assertThat(store.at("MNQ", T)).isNull();   // nothing is read until refresh
        store.refresh();
        GexSnapshot ndx = store.at("MNQ", T);
        assertThat(ndx.toFutures(ndx.callWall())).isCloseTo(20301.0, within(1e-6));   // ratio, not a fixed +200
        assertThat(ndx.flip()).isNaN();
        assertThat(store.at("MES", T).netGex()).isNegative();
        assertThat(store.at("MES", T).callWall()).isNaN();
        assertThat(store.at("MGC", T)).isNull();
    }

    @Test
    void historyReturnsTheLatestRowAtOrBeforeTheDecision() throws IOException {
        Path f = dir.resolve("h.csv");
        Files.writeString(f, "# comment\n" + HEADER
                + "2026-12-21T14:00:00Z,NDX,20000,20200,-1,20100,19500,19900\n\n"
                + "2026-12-22T14:00:00Z,NDX,20000,20200,1,,,\n");
        GexStore store = new GexStore(f);
        store.refresh();
        assertThat(store.at("MNQ", T).netGex()).isEqualTo(1);
        assertThat(store.at("MNQ", T.minusMillis(1)).netGex()).isEqualTo(-1);
        assertThat(store.at("MNQ", Instant.parse("2026-12-21T13:59:59Z"))).isNull();
    }

    @Test
    void changedBrokenAndDeletedFiles() throws IOException {
        Path f = dir.resolve("h.csv");
        GexStore store = new GexStore(f);
        store.refresh();
        assertThat(store.at("MNQ", T)).isNull();
        Files.writeString(f, HEADER + "2026-12-22T14:00:00Z,NDX,20000,20200,1,,,\n");
        store.refresh();
        assertThat(store.at("MNQ", T)).isNotNull();
        Files.writeString(f, HEADER + "2026-12-22T14:00:00Z,NDX,20000,oops,1,,,\n");
        store.refresh();
        assertThat(store.at("MNQ", T)).isNull();
        Files.writeString(f, HEADER + "2026-12-22T14:00:00Z,NDX,20000,20200,-1.25,,,\n");
        store.refresh();
        assertThat(store.at("MNQ", T)).isNotNull();
        Files.delete(f);
        store.refresh();
        assertThat(store.at("MNQ", T)).isNull();
    }

    @Test
    void badRowsNameTheLine() throws IOException {
        Path f = dir.resolve("h.csv");
        Files.writeString(f, HEADER + "2026-12-22T14:00:00Z,NDX,20000,6060,1,,,\n");   // MES price typed for NDX
        assertThatThrownBy(() -> GexFile.load(f)).isInstanceOf(IOException.class).hasMessageContaining("line 2").hasMessageContaining("plausible");
        Files.writeString(f, HEADER + "2026-12-22,NDX,20000,20200,1,,,\n");
        assertThatThrownBy(() -> GexFile.load(f)).isInstanceOf(IOException.class);
        Files.writeString(dir.resolve("x.json"), "{}");
        assertThatThrownBy(() -> GexFile.load(dir.resolve("x.json"))).isInstanceOf(IOException.class);
    }
}
