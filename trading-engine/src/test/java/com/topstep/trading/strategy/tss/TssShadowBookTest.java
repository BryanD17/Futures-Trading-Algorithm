package com.topstep.trading.strategy.tss;

import com.topstep.trading.domain.Candle;
import com.topstep.trading.strategy.tss.TssShadowBook.Exit;
import com.topstep.trading.strategy.tss.TssShadowBook.Result;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The backtest's fill rules (docs/v7/BACKTEST.md section 4) on the default 20 MNQ: target 12.5 points, stop 41.75, one tick of slippage. */
class TssShadowBookTest {

    private static final Instant T0 = Instant.parse("2026-10-05T00:05:00Z");
    private final TssShadowBook book = new TssShadowBook(TssConfig.defaults());
    private int minute;

    private Candle next(double open, double high, double low, double close) {
        return new Candle("MNQ", T0.plusSeconds(60L * minute++), open, high, low, close, 10);
    }

    private Result longAt(double open) {
        book.enter(1, T0, "ASIA_OPEN leg 1 (20:00)");
        return book.onCandle(next(open, open, open, open));
    }

    @Test void theEntryFillsAtTheNextOpenOneTickWorse() {
        assertThat(longAt(30000)).isNull();
        assertThat(book.open().entry()).isEqualTo(30000.25);
        assertThat(book.open().stop()).isEqualTo(30000.25 - 41.75);
        assertThat(book.open().target()).isEqualTo(30000.25 + 12.5);
        assertThat(book.busy()).isTrue();
        assertThat(book.openPnl(30010.25)).isEqualTo(400);
        assertThatThrownBy(() -> book.enter(1, T0, "x")).isInstanceOf(IllegalStateException.class);
    }

    @Test void theTargetNeedsOneTickThroughAndFillsAtItsPrice() {
        longAt(30000);
        assertThat(book.onCandle(next(30005, 30012.75, 30004, 30010))).as("touched, not through").isNull();
        Result r = book.onCandle(next(30010, 30013, 30009, 30012));
        assertThat(r.how()).isEqualTo(Exit.TARGET);
        assertThat(r.exit()).isEqualTo(30012.75);
        assertThat(r.pnl()).isEqualTo(500);
        assertThat(book.busy()).isFalse();
    }

    @Test void aTargetInTheCandleThatFilledTheEntryDoesNotCount() {
        book.enter(1, T0, "leg");
        assertThat(book.onCandle(next(30000, 30100, 29999, 30050))).isNull();
        assertThat(book.open()).isNotNull();
    }

    @Test void stopAndTargetInOneCandleIsTheStop() {
        longAt(30000);
        Result r = book.onCandle(next(30000, 30100, 29900, 30050));
        assertThat(r.how()).isEqualTo(Exit.STOP);
        assertThat(r.exit()).isEqualTo(30000.25 - 41.75 - 0.25);
        assertThat(r.pnl()).isEqualTo(-1680);
        assertThat(r.loss()).isTrue();
    }

    @Test void entryAndStopInOneCandleIsALossAtTheStop() {
        book.enter(1, T0, "leg");
        Result r = book.onCandle(next(30000, 30001, 29900, 29950));
        assertThat(r.how()).isEqualTo(Exit.STOP);
        assertThat(r.entry()).isEqualTo(30000.25);
        assertThat(r.exit()).isEqualTo(30000.25 - 41.75 - 0.25);
    }

    @Test void aGapThroughTheStopFillsAtTheOpen() {
        longAt(30000);
        Result r = book.onCandle(next(29900, 29910, 29890, 29905));
        assertThat(r.how()).isEqualTo(Exit.STOP);
        assertThat(r.exit()).isEqualTo(29900 - 0.25);
        assertThat(r.pnl()).isEqualTo((29899.75 - 30000.25) * 40);
    }

    @Test void shortsAreMirrored() {
        book.enter(-1, T0, "leg");
        book.onCandle(next(30000, 30000, 30000, 30000));
        assertThat(book.open().entry()).isEqualTo(29999.75);
        assertThat(book.open().stop()).isEqualTo(29999.75 + 41.75);
        assertThat(book.open().target()).isEqualTo(29999.75 - 12.5);
        assertThat(book.onCandle(next(29995, 29996, 29987.25, 29990))).as("touched, not through").isNull();
        Result r = book.onCandle(next(29990, 29991, 29987, 29988));
        assertThat(r.how()).isEqualTo(Exit.TARGET);
        assertThat(r.pnl()).isEqualTo(500);

        book.enter(-1, T0, "leg");
        book.onCandle(next(30000, 30000, 30000, 30000));
        Result gap = book.onCandle(next(30100, 30110, 30090, 30100));
        assertThat(gap.how()).isEqualTo(Exit.STOP);
        assertThat(gap.exit()).isEqualTo(30100.25);
    }

    @Test void aCloseAtTheMarketIsTheCloseOneTickWorse() {
        longAt(30000);
        Result r = book.closeNow(next(30003, 30004, 30002, 30003.5));
        assertThat(r.how()).isEqualTo(Exit.TIME);
        assertThat(r.exit()).isEqualTo(30003.25);
        assertThat(r.pnl()).isEqualTo(120);
        assertThat(book.closeNow(next(1, 1, 1, 1))).isNull();
    }

    @Test void aPendingEntryCanBeWithdrawn() {
        book.enter(1, T0, "leg");
        book.cancelPending();
        assertThat(book.busy()).isFalse();
        assertThat(book.onCandle(next(30000, 30000, 30000, 30000))).isNull();
        assertThat(book.open()).isNull();
    }
}
