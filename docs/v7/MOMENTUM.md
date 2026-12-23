# The momentum strategy

`config/profiles/practice.properties` now switches the practice account to this strategy. The older strategy (called V7)
keeps running next to it, but only writes down what it would have done. The two never trade at the same time.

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

So a trade can last from half an hour to most of the day, and many days have none.

## How it protects the account

- **Stop:** 0.45% of the price away, but never more than the $250 a trade may lose. The order goes to Topstep as soon as
  the entry is noticed as filled (about 2 seconds). Fees, and a price that jumps over the stop, come on top.
- If $250 allowed only a stop closer than 0.30%, it does not trade: that was never tested.
- **Entry:** a limit 8 ticks (2 points) worse than the last price, so it fills at once but not at any price. Not filled
  after 3 minutes: cancelled, and nothing more until the next half hour.
- **From long to short** (or back): it closes first, checks that Topstep shows no position, and enters a minute later.
- The daily loss limit, maximum loss limit, kill switch, news pause and the 15:45 safety close work as before. **Pause**
  stops new trades; an open trade is still closed by the rules above.
- **Flatten All** closes the trade, but the next half hour may open a new one. To stay out, press Pause as well.
- **No prices for 10 minutes** while a trade is open: it closes the trade.
- There is a profit target order 4% away, only because the engine needs one. It is not meant to be reached.

## What you see in window 1

At the start, in the block `V7 BOOT SUMMARY`:

    strategy   MOMENTUM (1 MNQ, stop 0.45% of price but at most $250, 14/14 days of history)

It needs all 14 days. If it says `MISSING HISTORY`, it will not trade; stop and start again.

Every half hour one line, for example (made-up numbers):

    [MOMENTUM] 10:30 close 30100.00 | upper 30060.03 | lower 29999.97 | vwap 30065.00 | have FLAT, want LONG -> enter

`NO DECISIONS today` means that prices are missing (for example the 09:30 minute), so its lines would be wrong.
`SHADOW` marks what V7 would have done.

## Switch back to V7

In `~/topstep-trading/engine.properties` set `live.strategy=V7`, then stop and start the engine. Do it with no trade open.
Any value other than `V7` or `MOMENTUM` stops the start with an error.

## What is unproven

- Backtest on TradingView candles May 2019 - Dec 2026 with these limits: 1,555 trades, about 41% winners, about +$28,100
  with one MNQ after costs, worst drop of closed trades $1,905, 2019 slightly negative; not a promise.
- That worst drop is close to the $2,000 maximum loss of the account. A losing streak a little worse than any in the test
  ends the account.
- It was good on the Nasdaq only. The same rules on the S&P 500 (MES) came out flat, so it may be luck.
- **It has not had a single real fill yet.** The order code was tested against a fake broker. Watch the first trades from
  start to finish.
- The backtest entered at the closing price and traded through news. The engine enters up to about half a minute later (it asks for
  prices every 30 seconds), and not at all
  during the news pause (the 10:00 decision is skipped when a big number is released at 10:00).

## Know this

- **Do not run it on days when the market closes early.** The 10-minute check notices only after the market has closed,
  when a closing order can no longer fill.
- Do not trade MNQ by hand on the same account: it would treat your position as its own.
