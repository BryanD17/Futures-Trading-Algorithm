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

Topstep Trading Combine numbers as published on help.topstep.com on Dec 23 2026: loss limit trails the end-of-day balance and stops
at the starting balance; best day at most 55% of the profit; the daily loss limit is optional.

| Account | MNQ | Passed | Blown | Typical time to pass |
|---|---|---|---|---|
| 50K: $2,000 loss limit, $1,000 daily, $3,000 target | 1 | 62% | 38% | 89 trading days |
| same | 2 | 48% | 52% | 36 |
| 100K: $3,000, $2,000 daily, $6,000 target | 1 | 89% | 11% | 206 |
| 150K: $4,500, $3,000 daily, $9,000 target | 1 | 100% | 0% | 313 |
| same | 2 | 74% | 26% | 152 |

Other firms' rules, without a consistency rule: $2,000 intraday trail 45% passed, $1,200 intraday trail 19% passed (one MNQ, $3,000 target).
The same trades with the edge taken out pass the 50K 16% of the time (without the consistency rule, where the real trades pass 64%).
Starts overlap, so these are not independent tests, and one price history produced all of them. Treat 100% as "did not fail in this
history", not as "cannot fail". Starts still open when the data ended are left out.

## Profit lock

Once the day has been up 2R ($500), at the next 30m close set a floor at half of the best gain, and stop for the day if it is hit.
Total 199R against 190R, worst slump 9R against 16R. Passed with it: 50K 68% (against 62%), 100K 100% (89%), 150K with two MNQ 86% (74%).
Better in both halves on the 50K (56% against 49%, 75% against 70%). It must only move at 30m closes: a check inside the bar can cut
the total to 111R. An earlier version of this test credited the floor price after price had already passed it; these numbers are corrected.

## Pass in 1 or 2 days (50K, $3,000 target, $1,000 daily loss)

Script: `pine/lab/account_sim.js`. 2-day account: stop for the day at +$1,500. 1-day account: no daily cap. No time limit on either;
the last two columns count only accounts that finished that fast. Starts are days with a trade (54% of days). Plain exit, no profit lock.

| Account, loss rule | MNQ | Passed in the end | Blown | Passed on day 1 | Passed within 2 days |
|---|---|---|---|---|---|
| 2-day, $2,000 end-of-day | 1 | 67% | 33% | - | 0% |
| | 3 | 51% | 49% | - | 2.9% |
| | 6 | 37% | 63% | - | 6.1% |
| 1-day, $2,000 end-of-day | 1 | 66% | 34% | 0.1% | 0.3% |
| | 3 | 51% | 49% | 2.7% | 6.1% |
| | 6 | 49% | 51% | 16% | 24% |
| | 10 | 46% | 54% | 23% | 33% |
| 2-day, $1,200 intraday | 1 | 21% | 79% | - | 0% |
| | 3 | 7% | 93% | - | 0.8% |
| 1-day, $1,200 intraday | 1 | 21% | 79% | 0% | 0.1% |
| | 3 | 6% | 94% | 0.1% | 1.0% |
| | 6 | 1% | 99% | 0.3% | 0.6% |

With the edge removed, a 1-day account with 6 MNQ still passes 32% of the time and one with 1 MNQ 19%: at size, luck does most of the work.
The daily loss is assumed to stop exactly at $1,000; real fills at 6 or more contracts would be worse.

### 2-day account with a real 50% best-day rule

Owner's clarification: total $3,000 to $3,200, best day at most 50% of the total. 50K, $2,000 end-of-day trail, $1,000 daily loss.
Passes when the total is at least $3,000 and at least twice the best day.

| MNQ | Stop for the day at +$1,500 | at +$1,600 | never |
|---|---|---|---|
| 1 | 67% | 66% | 65% |
| 2 | 59% | 56% | 52% |
| 3 | 51% | 50% | 41% |
| 4 | 42% | 41% | 34% |
| 6 | 37% | 36% | 28% |

Passed within 2 days, stopping at +$1,600: 0%, 0.2%, 2.3%, 3.0%, 5.6% for 1, 2, 3, 4, 6 MNQ. With the winning-day lock and one MNQ: 71%.
$1,200 intraday trail, stopping at +$1,600: 21%, 9%, 6% for 1, 2, 3 MNQ.
