# Rules fixed before looking at the holdout (May 2025 and earlier)

Picked from 266 filled signals, Apr 28 2025 - Dec 22 2026, after 24,225 combinations were tried.
All use the V7 stop, T1 target, and stop to breakeven once 1R up. Cost 3 ticks round trip.

- C0 no breaker entries, no 08:00-09:30 ET, entry on the discount side of VWAP (long below, short above)
- C1 C0's VWAP rule + 1h swing trend with the trade + no breaker entries
- C2 1h swing trend with the trade + no breakers + no 08:00-09:30 ET
- C3 a 15m FVG supports the entry and an opposing 15m FVG lies on the way to T1
- C4 POST_SWEEP model + no breakers + FVG support on 2 or more of 5m/15m/1h/4h
- C5 sweep score >= 7 + 1h swing trend with the trade + no 08:00-09:30 ET

Pass = average result above 0 after costs AND at least 30 trades on the holdout.
