# Momentum: timeframes, sessions, exits, and prop-account survival (Dec 23 2026)

MNQ, TradingView candles through bar replay, 4 ticks cost per round trip, stop 0.45% of price, flat by 15:30 ET.
R = the amount risked (about $250 per MNQ at today's price). "Old" / "new" are two separate halves of the history.
Scripts: `pine/lab/lab4.pine` (scan), `pine/lab/lab5.pine` (bar-by-bar record used for the account simulation).

## Timeframe and session (plain exit)

| | Old | New |
|---|---|---|
| 30m New York (2019-22 / 2023-26) | 787 trades, +0.104R | 776 trades, +0.139R |
| 15m New York (Aug 2021-23 / 2024-26) | 705, +0.079R | 748, +0.114R |
| 5m New York (Jul 2024-Oct 2025 / Oct 2025-Dec 2026) | 395, +0.094R | 376, -0.005R |
| 30m London | 1164, -0.042R | 1343, -0.023R |
| 30m Asia | 1174, -0.041R | 1164, +0.027R |

London lost on every timeframe in both halves. Asia lost in the old half and won in the new one on every timeframe: not reliable.

## Exits (30m New York, total over all years)

plain 190R, target 2R 181R, breakeven at 1R 145R, keep 50% of the best gain 134R, breakeven at 0.5R 116R,
half off at 1R then breakeven 105R. Half off at 1R wins most often (about 45%) and earns the least but one.

## Combined with the old setup

- OTE pullback only in momentum's direction: 26 to 50 trades per timeframe, mixed signs. Too rare to judge, nothing usable.
- Momentum signal, then wait for a pullback: to the band edge 49R, by a third of the risk 87R. The best trades never pull back.
- Volatile days: +0.24R per trading day against +0.13R on calm days. Both positive, so calm days are not skipped.

## Losing streaks (2019-2026, 1,065 days with a trade)

477 green days, 588 red. Longest run of red days 8. Red runs of 5 or more: 22. Longest wait for a new high: 250 trading days.
Worst slump 16R, about $4,000 with one MNQ at today's price. (The $1,905 quoted elsewhere is in the smaller dollars of each year.)
The best 10% of days made 335R; all other days together lost 145R.

## Prop accounts: one simulated account started on every trading day, today's dollars

| Account | Contracts | Passed | Blown |
|---|---|---|---|
| 50K: $2,000 end-of-day trail, $1,000 daily loss, $3,000 target | 1 | 64% | 36% |
| same | 2 | 55% | 45% |
| 50K: $2,000 intraday trail | 1 | 45% | 55% |
| 50K: $1,200 intraday trail | 1 | 19% | 81% |
| 100K: $3,000 / $2,000 daily / $6,000 target | 1 | 89% | 11% |
| 150K: $4,500 / $3,000 daily / $9,000 target | 1 | 100% | 0% |
| same | 2 | 74% | 26% |

The same trades with the edge taken out pass the 50K 16% of the time. Median time to pass the 50K with one MNQ: 68 trading days.
Starts overlap, so these are not independent tests, and one price history produced all of them. Treat 100% as "did not happen in this
history", not as "cannot happen".

## Profit lock

Once the day has been up 2R ($500), at the next 30m close set a floor at half of the best gain, and stop for the day if it is hit.
Total 199R against 190R, worst slump 9R against 16R, 50K pass rate 68% against 64%, 150K with two contracts 86% against 74%.
Not a clear win in the old half on the 50K (57% against 55%). It must only move at 30m closes: a check inside the bar can cut the
total to 111R. An earlier version of this test credited the floor price after price had already passed it; these numbers are corrected.
