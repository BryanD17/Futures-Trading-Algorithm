# The TSS strategy (Tri-Session Scalp)

This page describes TSS **alone**, with `live.strategy=TSS` on one account. It is the second strategy of V8
([MULTI_ACCOUNT_SPEC.md](MULTI_ACCOUNT_SPEC.md), section 4). Running it on a second account next to model 1, with the
hedge interlock between them, comes with V8 PR 4. **It starts in SHADOW mode**: it books what it would have done and sends
nothing. Read "What is unproven" before switching that off.

## What it does

It trades MNQ (Micro Nasdaq) at the opening minutes of a session, with a fixed target and a fixed stop. All times below are
New York time.

1. **Windows.** A window starts at a session opening: `ASIA_OPEN` 20:00, `LONDON_OPEN` 03:00, `LONDON_CLOSE` 10:45,
   `NY_AM` 09:30, `NY_PM_CLOSE` 15:30. The practice settings use the Asia and London opens.
2. **Legs.** Each window has three legs of 15 minutes: 20:00, 20:15, 20:30. The first 5-minute candle of a leg is its
   signal candle.
3. **Direction** (`tss.direction=WINDOW_TREND`): at the close of the signal candle (20:05 for the first leg) it compares
   that close with the **open of the window's first candle** (20:00). Higher: long. Lower: short. Equal: nothing.
   The alternative `TWO_CANDLE` waits for the leg's first two 5-minute candles and enters when both closed the same way.
4. **Entry** at the market when the signal candle closes, 20 contracts, with a bracket at once: target $500 away
   (12.5 points), stop $1,667 away (41.75 points). It holds until one of them fills.
5. **One trade at a time.** A leg whose decision comes while a trade is open, or while the day has ended, or that the
   hedge interlock refuses, is **skipped**. It is never taken later.

**The day** is the Topstep trading day: it starts at 17:00 Chicago (18:00 New York), so the Asia open at 20:00 on Sunday
belongs to Monday. The day ends early:

- **Day cap** (`tss.maxDailyProfit`, $1,500): once the day is up that much, open trade included and before fees, the trade
  is closed at the market and nothing more is opened. Checked on every 1-minute candle, so the day can end a little below
  the amount, as with `momentum.maxDailyProfit`.
- **Stop after losses** (`tss.stopAfterLosses`, 1): after that many losing trades the day is over. Any trade closed with a
  loss counts, however small.
- **Loss cap** (`tss.maxDailyLoss`, off): when set, the day ends once it is down that much, open trade included. The account's
  own daily loss limit and $2,000 maximum loss work as before, whatever this says.
- **Flat by 16:10.** Whatever is still open at 16:10 is closed; no leg decides after 16:00. In LIVE the engine's own
  14:45 Chicago (15:45 New York) safety net comes first, so the `NY_PM_CLOSE` window is, in practice, one leg at 15:30.
- **Maximum hold** (`tss.maxHoldMinutes`, off): when set, a trade held that long is closed at the market.

**Phase.** The booked profit of the account is counted towards the $3,000 evaluation target (`account.phase=EVAL`). At the
target the strategy stops and says so. The best day's share of the phase profit is shown against Topstep's 55% consistency
rule; it is informational, it ends nothing. `account.phase=FUNDED` counts the same way and never stops.

**Holidays and early closes** (US exchange holidays, Christmas Eve, the day after Thanksgiving) have no legs; the Asia open
on the evening before a holiday belongs to the holiday and is skipped too. Weekends: Friday 20:00 belongs to Saturday, so
there is none.

**A restart during the day** changes nothing: the day is saved in `~/topstep-trading/tss.A.state` after every candle, an
ended day stays ended. A trade that was open when the engine stopped and is gone when it starts again has an unknown
result: the day ends and a warning asks you to compare with TopstepX. A damaged state file is kept as `tss.A.state.bad`
and the strategy starts fresh.

## Every key

| Key | Default | Meaning |
|---|---|---|
| `tss.windows` | `ASIA_OPEN,LONDON_OPEN` | of `ASIA_OPEN` (20:00), `LONDON_OPEN` (03:00), `LONDON_CLOSE` (10:45), `NY_AM` (09:30), `NY_PM_CLOSE` (15:30); any order, any case |
| `tss.legsPerWindow` | `3` | 15-minute legs from the window start, 1 to 6 |
| `tss.direction` | `WINDOW_TREND` | or `TWO_CANDLE`, see above |
| `tss.contracts` | `20` | MNQ contracts a trade, 1 to 50 |
| `tss.targetDollars` | `500` | $ a trade makes at the target, before fees; the distance in points is this ÷ (contracts × $2), rounded to the tick |
| `tss.stopDollars` | `1667` | $ a trade loses at the stop, before fees; same arithmetic (41.75 points, $1,670 at 20 contracts) |
| `tss.maxDailyProfit` | `1500` | day cap in $, open trade included; `0` = off |
| `tss.stopAfterLosses` | `1` | losing trades that end the day; `0` = never |
| `tss.maxHoldMinutes` | `0` | close a trade held this long; `0` = hold to target or stop |
| `tss.maxDailyLoss` | `0` | $ lost, open trade included, at which the day ends; `0` = off |
| `tss.mode` | `SHADOW` | `SHADOW` books, sends nothing; `LIVE` sends orders |
| `account.phase` | `EVAL` | `EVAL` or `FUNDED`, shared with model 1 |

Every value is checked at the start. A number that cannot be read, a window that does not exist, a mode other than
`SHADOW` or `LIVE`: the engine stops with the reason instead of guessing. `tss.targetPoints` and `tss.stopPoints` are
not keys: the points follow from the dollars and the contracts and are printed in the boot summary line.

**LIVE on one account (`live.strategy=TSS`, no `accounts.keys`):** the engine enforces a $1,000 daily loss limit for the
account. One stop risks $1,670, so `tss.mode=LIVE` refuses to start with the defaults. It starts when the stop fits under
$1,000: at the tested 41.75 points that is `tss.contracts=11`, `tss.stopDollars=917`, `tss.targetDollars=275`. SHADOW is
not affected. **As the TSS account of the fleet (`accounts.B.strategy=TSS`, V8 PR 4)** the account has its own limits,
the $2,000 maximum loss (or `tss.maxDailyLoss` when set) and the `tss.*` day limits, so the defaults start in LIVE; the
hedge interlock is asked before every leg, in SHADOW too ([START_HERE_V8.md](START_HERE_V8.md)).

## What SHADOW means

No order of any kind reaches Topstep; the tests assert that the broker sees zero `placeOrder` calls. Every would-be trade
is filled on the live 1-minute candles with the **backtest's rules** (docs/v7/BACKTEST.md, section 4), every doubt against
the trade:

- the market entry fills at the **next** candle's open, one tick worse;
- the target needs price one tick through it and fills at its price; a target in the candle that filled the entry does
  not count;
- the stop fills at the stop or at the candle's open if that is worse (a gap through the stop), one tick worse again;
  **stop and target in one candle is the stop**;
- a close at the market (day cap, 16:10, maximum hold) fills at the candle's close, one tick worse.

Fees are not counted anywhere in the engine, here neither. Shadow results are booked with the same day and phase
accounting as real ones, so SHADOW shows exactly where LIVE would have stopped for the day. They are tagged `SHADOW` in
the telemetry rows, in the trade journal at shutdown, and in `~/topstep-trading/tss.A.trades.csv`, one line per trade
(mode, day, leg, side, entry and exit time and price, how it ended, P&L, day P&L). Switching `tss.mode` drops the saved
shadow day and phase: they were not real.

## What you see in window 1

At the start, in the block `V7 BOOT SUMMARY`:

    strategy   TSS (20 MNQ, target $500 / stop $1,667 a trade, windows ASIA_OPEN+LONDON_OPEN, mode SHADOW, day cap $1,500, stops after 1 loss)
               V7 only logs (SHADOW): of what follows only the news pause touches TSS; TSS in mode SHADOW sends nothing at all

Before it, one `[TSS]` line with the phase and the state file. At the first candle of a trading day, its legs:

    [TSS] 2026-12-29: 6 legs, ASIA_OPEN leg 1 (20:00), ASIA_OPEN leg 2 (20:15), ... LONDON_OPEN leg 3 (03:30) ET; phase EVAL, phase profit +$0.00 of $3,000, ...

Then one line per decision (made-up numbers):

    [TSS] SHADOW ASIA_OPEN leg 1 (20:00) close 30010.00 vs window open 30000.00 -> LONG 20 MNQ at the market, target 12.50 points ($500), stop 41.75 points ($1,670) (no order is sent)
    [TSS] SHADOW ASIA_OPEN leg 1 (20:00) filled LONG 20 MNQ at 30010.25, stop 29968.50, target 30022.75
    [TSS] SHADOW ASIA_OPEN leg 1 (20:00) TARGET 30010.25 -> 30022.75: +$500.00, day +$500.00 after 1 trade(s), 0 loss(es); phase EVAL, ...
    [TSS] ASIA_OPEN leg 2 (20:15) close 30000.00 vs window open 30000.00 -> no direction, no trade
    [TSS] LONDON_OPEN leg 1 (03:00) SKIPPED (DAY_ENDED): ... -> want SHORT, but DAILY PROFIT STOP: the day was up +$1,500.00, limit $1,500.00

`SKIPPED (...)` names why: `POSITION` (a trade is open), `DAY_ENDED`, `GATE` (the hedge interlock said no), `TIME` (after
16:00), `NO_DATA` (the window's 20:00 candle or the leg's first minutes were never seen, usually a start in the middle of a
window). In LIVE the same lines say `LIVE`, the entry line shows the limit price (8 ticks through the market, like
momentum), and `filled` repeats what the engine holds. `[TSS] DAILY PROFIT STOP` / `STOP AFTER LOSSES` / `DAILY LOSS STOP`
end the day. The dashboard's gate table shows every one of these as `TSS_*`, `SHADOW_ENTRY`, `SHADOW_EXIT`, `DAY_ENDED`.

## What is unproven

- **The direction rule has no edge that the data can show.** On 2.5 years of 5-minute MNQ data, TSS's target was reached
  before its stop in 77-82% of trades. A coin flip for the direction, with the same target and stop, reaches it just as
  often: with a stop 3.3 times as far as the target, most trades touch the target first whatever the side. The rate says
  nothing about the rule.
- **The 2026 result was picked from the same year it is measured on.** The month-by-month figure that made the case,
  +$4,851 for February to December 2026 at 20 MNQ with four paying months, is the best of **47,628 combinations** of
  windows, legs, direction rule, target, stop and day limits, tried on that same year. A result selected that way is
  expected to look good on the data it was selected from and says little about the next year.
- **One loss is the size of three wins.** With a $1,667 stop against a $500 target, a run of four losing days, each ending
  at the first stop, is more than the account's $2,000 maximum loss allows. The day cap and the one-loss rule limit a day,
  not a week.
- **That is why it runs in SHADOW first.** The spec asks for at least ten trading days of shadow results on the practice
  account before `tss.mode=LIVE`, compared with what the dashboard shows for the same minutes. The shadow fills are the
  backtest's pessimistic rules; real fills at the opening minutes of Asia and London, with 20 contracts, can be worse.
- **It has not had a single real fill yet.** The LIVE order path is the momentum path (one limit 8 ticks through the market,
  the bracket from the fill), tested against a fake broker only.
- The week in `trading-engine/src/test/resources/tape/real_MNQ_1m.json` (21-28 September 2026) books 13 targets and 1 stop
  in shadow, +$4,820. It is a test of determinism, not of the strategy: a quiet week with a stop that wide proves nothing.

## Know this

- Do not trade MNQ by hand on the same account: in LIVE the strategy treats the position as its own and closes it by its
  rules.
- The holidays are worked out by rule. A one-off closing is not known to it: do not run it then.
- `LONDON_CLOSE` (10:45) overlaps model 1's hours. The spec keeps it off when another account runs model 1; the interlock
  of PR 4 refuses an opposing position between the two accounts either way.
