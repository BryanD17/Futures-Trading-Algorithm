# The momentum strategy

This page describes momentum trading **alone**, with `live.strategy=MOMENTUM`. The older strategy (called V7) then keeps running
next to it, but only writes down what it would have done. The practice settings now use both together, which changes the size, the stop
and the daily limits: [MODEL1.md](MODEL1.md).

## What it does

It trades one MNQ contract (Micro Nasdaq), between 10:00 and 15:30 New York time. All times below are New York time.

1. **The normal range.** For each half hour of the day it knows how far the price usually is from the 09:30 open: the
   average of the last 14 trading days. Around today's open and yesterday's close this gives an upper and a lower line.
2. **Every half hour, from 10:00 to 15:00, it looks once.**
   - Price above the upper line and above the day's average price (VWAP): it wants to be long.
   - Price below the lower line and below that average: it wants to be short.
   - It holds a trade, and price is no longer beyond both the line and the average: it closes the trade.
   - Otherwise it changes nothing.
3. **At 15:30 it closes whatever is open.**

So a trade can last from half an hour to most of the day, and some days have none.

**Holidays and early closes are skipped**: on US stock exchange holidays and on the days the market closes early (such as
24 December and the day after Thanksgiving) it opens nothing, and closes a trade that is somehow still open.

**Daily profit lock** (`momentum.profitLock`, on in the practice settings). R is what one trade risks, about $250. Once
the day has been up 2R, it stops for the day when half of the day's best result is given back. That limit is set and raised
only at the end of a half hour, never in between: moving it faster ruined the result in the tests. After a first start later than
10:00 the lock is off for the rest of that day, because the engine does not know the earlier trades.

**Daily profit stop** (`momentum.maxDailyProfit`, $1,550 in the practice settings): once the day is up that many dollars, open
trade included and before fees, it closes the trade and stops for the day. To change it, edit the number in
`~/topstep-trading/engine.properties` and start again; `0` switches it off. It checks once a minute and closes at the market
price, so the day can end a little below the amount. After a first start later than 10:00 it counts from that start.

**A restart during the day** changes neither: the day is saved in `~/topstep-trading/momentum.state`, so an ended day stays ended.
A trade that closed while the program was off is not counted.

## How it protects the account

- **Stop:** 0.45% of the price away, but capped at just under the $250 a trade may lose. With MNQ above about 27,700 the cap
  decides, so the stop is slightly tighter than the 0.45% that was tested. The order goes to Topstep as soon as
  the entry is noticed as filled (about 2 seconds). Fees, and a price that jumps over the stop, come on top.
- If $250 allowed only a stop closer than 0.30%, it does not trade: that was never tested.
- **Entry:** a limit 8 ticks (2 points) worse than the last price, so it fills at once but not at any price. Not filled
  after 3 minutes: cancelled, and nothing more until the next half hour.
- **From long to short** (or back): it closes first, checks that Topstep shows no position, and enters a minute later.
- The daily loss limit, maximum loss limit, kill switch, news pause and the 15:45 safety close work as before. **Pause**
  stops new trades; an open trade is still closed by the rules above.
- **Flatten All** closes the trade, but the next half hour may open a new one. To stay out, press Pause as well.
- **No prices for 10 minutes** while a trade is open: it closes the trade.
- **A closing order that fails** leaves the stop in place and is tried again with the next minute's price. If Topstep gives
  no answer although it did close the trade, the loss or gain is booked at the last known price, marked as an estimate.
- When momentum closes its trade, it closes **every** position the engine has, also MES or MGC left over from V7.
- There is a profit target order 4% away, only because the engine needs one. It is not meant to be reached.

## What you see in window 1

At the start, in the block `V7 BOOT SUMMARY`:

    strategy   MOMENTUM (1 MNQ, stop 0.45% of price but at most $250, profit lock on, daily profit stop $1550, 14/14 days of history)

It needs all 14 days. If it says `MISSING HISTORY`, it will not trade; stop and start again. In the first weeks after MNQ
moves to a new contract month (March, June, September, December) a restart may not help: the new contract can lack old bars.

Every half hour one line, for example (made-up numbers):

    [MOMENTUM] 10:30 close 30100.00 | upper 30060.03 | lower 29999.97 | vwap 30065.00 | have FLAT, want LONG -> enter

`NO DECISIONS today` means that prices are missing (for example the 09:30 minute), so its lines would be wrong.
`SHADOW` marks what V7 would have done.

## Switch back to V7

In `~/topstep-trading/engine.properties` set `live.strategy=V7`, then stop and start the engine. Do it with no trade open.
Any value other than `V7`, `MOMENTUM` or `COMBINED` stops the start with an error.

## What is unproven

- Backtest on TradingView candles May 2019 - Dec 2026 with these limits: 1,555 trades, about 41% winners, about +$28,100
  with one MNQ after costs, worst drop of closed trades $1,905, 2019 slightly negative; not a promise.
  Source: the script `pine/lab/lab3.pine` (branch `lab/v7-research`), run on 23 December 2026, stop 0.45%, closed at 15:30,
  one chart load per year, without the profit lock and the daily profit stop:

  | Year | Trades | Result | Worst drop |
  |---|---|---|---|
  | 2019 from May | 133 | -$131 | $687 |
  | 2020 | 210 | +$1,832 | $1,187 |
  | 2021 | 200 | +$3,122 | $1,289 |
  | 2022 | 241 | +$4,511 | $1,261 |
  | 2023 | 205 | +$3,213 | $1,086 |
  | 2024 | 190 | +$5,566 | $820 |
  | 2025 | 190 | +$1,943 | $1,863 |
  | 2026 | 186 | +$8,052 | $1,905 |

- **Those are dollars at the price level of each year.** MNQ costs far more now, so the same moves cost more. A repeat of
  the worst slump (16R) would be about **$4,000** with one MNQ at today's price: twice the $2,000 maximum loss of the account.
- Red days, losing streaks, other timeframes and the profit lock: [MOMENTUM_RESEARCH_2026-12-23.md](MOMENTUM_RESEARCH_2026-12-23.md).
- It was good on the Nasdaq only. The same rules on the S&P 500 (MES) came out flat, so it may be luck.
- **It has not had a single real fill yet.** The order code was tested against a fake broker. Watch the first trades from
  start to finish.
- The backtest entered at the closing price and traded through news. The engine enters up to about half a minute
  later (it asks for prices every 30 seconds), and not at all during the news pause (the 10:00 decision is skipped when a
  big number is released at 10:00) or on holidays and early-close days.

## Know this

- The holidays are worked out by rule. A one-off closing (a day of mourning, for example) is not known to it: do not run it then.
- Do not trade MNQ by hand on the same account: it would treat your position as its own.
