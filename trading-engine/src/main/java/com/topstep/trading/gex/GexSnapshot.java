package com.topstep.trading.gex;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * Gamma levels of one index at one moment, in INDEX points.
 *
 * @param asOf         when the data became known; a decision before this must not see it
 * @param spot         index price
 * @param futuresPrice price of the mapped future at the same moment as {@code spot}
 * @param netGex       net dealer gamma (only the sign is used)
 * @param callWall     NaN when unknown (also putWall, flip)
 */
public record GexSnapshot(Instant asOf, String underlying, double spot, double futuresPrice,
                          double netGex, double callWall, double putWall, double flip) {

    private static final Map<String, String> FUTURE_OF = Map.of("NDX", "MNQ", "SPX", "MES");

    public GexSnapshot {
        Objects.requireNonNull(asOf, "asOf");
        if (!FUTURE_OF.containsKey(underlying)) throw new IllegalArgumentException("underlying must be NDX or SPX, got " + underlying);
        if (!(spot > 0) || !(futuresPrice > 0)) throw new IllegalArgumentException(underlying + ": spot and futuresPrice must be > 0");
        double ratio = futuresPrice / spot;
        if (!(ratio > 0.9 && ratio < 1.1)) {
            throw new IllegalArgumentException(underlying + ": futuresPrice/spot = " + ratio + " is not plausible");
        }
        if (!Double.isFinite(netGex)) throw new IllegalArgumentException(underlying + ": netGex is missing");
        callWall = levelOrNaN(callWall);
        putWall = levelOrNaN(putWall);
        flip = levelOrNaN(flip);
    }

    private static double levelOrNaN(double v) { return v > 0 && Double.isFinite(v) ? v : Double.NaN; }

    /** Gold has no gamma source here. */
    public static boolean covers(String future) { return FUTURE_OF.containsValue(future); }

    /** The future these levels are for: NDX to MNQ, SPX to MES. */
    public String future() { return FUTURE_OF.get(underlying); }

    /** Index points to futures points by the ratio at the snapshot, so the carry scales with the level. */
    public double toFutures(double indexLevel) { return indexLevel * (futuresPrice / spot); }
}
