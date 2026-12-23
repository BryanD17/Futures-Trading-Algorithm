package com.topstep.trading.connector;

import com.topstep.trading.domain.Candle;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The 30-minute history of the momentum strategy, against a local fake gateway. */
class ThirtyMinuteBarsTest {

    private final Instant half = Instant.ofEpochSecond(Instant.now().getEpochSecond() / 1800 * 1800);
    private FakeTopstepX fake;
    private TopstepConnector connector;

    @BeforeEach void start() throws Exception {
        fake = new FakeTopstepX();
        fake.contractSearch.put("MNQ", "{\"contracts\":[{\"id\":\"CON.F.US.MNQ.Z26\",\"activeContract\":true}]}");
        connector = fake.connector();
        connector.sleeper = ms -> { };
    }

    @AfterEach void stop() { fake.close(); }

    private static FakeTopstepX.Scripted bars(Instant... opens) {
        StringBuilder s = new StringBuilder();
        for (Instant t : opens) s.append(s.isEmpty() ? "" : ",").append("{\"t\":\"").append(t).append("\",\"o\":1,\"h\":2,\"l\":0.5,\"c\":1.5,\"v\":7}");
        return new FakeTopstepX.Scripted(200, null, "{\"bars\":[" + s + "],\"success\":true,\"errorCode\":0}");
    }

    @Test void loadsTheRangeInChunksWithoutDuplicatesAndWithoutTheFormingBar() throws Exception {
        Instant old = half.minus(30, ChronoUnit.DAYS), mid = half.minus(20, ChronoUnit.DAYS), last = half.minusSeconds(1800);
        fake.bars.add(bars(old.plusSeconds(1800), old));   // newest first, as the gateway sends them
        fake.bars.add(new FakeTopstepX.Scripted(429, null, ""));
        fake.bars.add(bars(mid, old.plusSeconds(1800)));
        fake.bars.add(bars(mid.plusSeconds(1800)));
        fake.bars.add(bars(half, last));
        List<Candle> got = connector.fetchThirtyMinuteBars("MNQ", 35);
        assertThat(got.stream().map(Candle::getTimestamp)).containsExactly(old, old.plusSeconds(1800), mid, mid.plusSeconds(1800), last);
        assertThat(got.get(0).getVolume()).isEqualTo(7);
        List<FakeTopstepX.Call> calls = fake.callsTo("/api/History/retrieveBars");
        assertThat(calls).hasSize(5).allMatch(c -> c.body().contains("\"unit\":2") && c.body().contains("\"unitNumber\":30")
                && c.body().contains("\"includePartialBar\":false") && c.body().contains("CON.F.US.MNQ.Z26"));
        assertThat(Duration.ofDays(10).toMinutes() / 30).as("bars per chunk").isLessThan(1000);
    }

    @Test void aMissingPieceIsAnErrorNotAShortHistory() {
        fake.bars.add(bars(half.minus(30, ChronoUnit.DAYS)));
        assertThatThrownBy(() -> connector.fetchThirtyMinuteBars("MNQ", 35)).hasMessageContaining("no 30-minute bars for MNQ");
        fake.defaultBars = new FakeTopstepX.Scripted(429, null, "");
        assertThatThrownBy(() -> connector.fetchThirtyMinuteBars("MNQ", 35)).hasMessageContaining("rate limited");
    }
}
