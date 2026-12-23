package com.topstep.trading.entry;

import com.topstep.trading.domain.OrderSide;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * tools/tests/fixtures/entry_ladder_vectors.csv = this class's answers, which tools/tests/test_entry_ladder.py
 * checks the Pine port against. After an intended change: run once with -Dladder.vectors.write=true.
 */
class EntryLadderVectorsTest {
    private static final Path FILE = Path.of("..", "tools", "tests", "fixtures", "entry_ladder_vectors.csv");

    @Test
    void pineVectorsMatchThisClass() throws Exception {
        String now = vectors();
        if (Boolean.getBoolean("ladder.vectors.write")) Files.writeString(FILE, now);
        assertThat(Files.readString(FILE).replace("\r\n", "\n")).isEqualTo(now);
    }

    private static String vectors() {
        StringBuilder b = new StringBuilder("side,line,zoneLow,zoneHigh,oteLow,oteHigh,stop,quantity,weights,tick,tickValue,budget,rungs\n");
        int[] w = {3, 2, 1};
        double n = Double.NaN;
        row(b, OrderSide.BUY, 30000, 29996, 30004, 29990, 30010, 29982, 6, w, 250);
        row(b, OrderSide.SELL, 30000, 29996, 30004, 29990, 30010, 30018, 6, w, 250);
        row(b, OrderSide.SELL, 30636, 30634, 30638, 30605.5, 30673, 30674, 6, w, 250);
        row(b, OrderSide.BUY, 100, 95, 105, 99, 100, 90, 6, w, 10_000);
        row(b, OrderSide.BUY, 100, n, n, n, n, 90, 4, w, 10_000);
        row(b, OrderSide.BUY, 100, 99, 101, 98, 102, 50, 3, w, 20);
        row(b, OrderSide.BUY, n, 99, 101, 98, 102, 90, 3, w, 250);
        row(b, OrderSide.SELL, 100, 99, 101, 98, 102, n, 3, w, 250);
        row(b, OrderSide.BUY, 100, 99, 101, 98, 102, 90, 3, w, n);
        row(b, OrderSide.BUY, 100, 99, 101, 98, 102, 99, 3, w, 250);      // far edge on the stop
        Random r = new Random(5);
        for (int i = 0; i < 600; i++) {
            boolean buy = r.nextBoolean();
            double line = 30000 + r.nextInt(3200) * 0.125;                  // half ticks exercise the rounding
            double lo = line - r.nextInt(80) * 0.125;
            double hi = line + r.nextInt(80) * 0.125;
            double stop = buy ? line - (1 + r.nextInt(240)) * 0.25 : line + (1 + r.nextInt(240)) * 0.25;
            int[] ww = i % 3 == 0 ? new int[] {r.nextInt(4), r.nextInt(4), 1 + r.nextInt(3)} : w;
            row(b, buy ? OrderSide.BUY : OrderSide.SELL, line,
                    r.nextInt(12) == 0 ? n : lo, r.nextInt(12) == 0 ? n : hi,
                    r.nextInt(12) == 0 ? n : line - r.nextInt(60) * 0.25, r.nextInt(12) == 0 ? n : line + r.nextInt(60) * 0.25,
                    stop, 1 + r.nextInt(12), ww, 1 + r.nextInt(400));
        }
        return b.toString();
    }

    private static void row(StringBuilder b, OrderSide side, double line, double zl, double zh, double ol, double oh,
                            double stop, int q, int[] w, double budget) {
        List<EntryLadder.Rung> l = EntryLadder.plan(side, line, zl, zh, ol, oh, stop, q, w, 0.25, 0.5, budget);
        String rungs = l.stream().map(x -> x.price() + "x" + x.quantity()).collect(Collectors.joining(" "));
        b.append(side).append(',').append(line).append(',').append(zl).append(',').append(zh).append(',').append(ol)
                .append(',').append(oh).append(',').append(stop).append(',').append(q).append(',')
                .append(w[0] + " " + w[1] + " " + w[2]).append(",0.25,0.5,").append(budget).append(',').append(rungs).append('\n');
    }
}
