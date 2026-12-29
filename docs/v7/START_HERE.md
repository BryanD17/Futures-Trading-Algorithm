# Start here (Mac, Topstep practice account)

> **V8 (two accounts, one engine):** this page is for one account. To run model 1 on one practice account and the
> Tri-Session Scalp on a second one, with the hedge interlock and the Accounts dashboard, read this page first and then
> [docs/v8/START_HERE_V8.md](../v8/START_HERE_V8.md). Without `accounts.keys` in `engine.properties` nothing changes.

The program on your Mac trades up to 5 MNQ contracts, one trade at a time, on your **Topstep practice account** through the
TopstepX API. It uses **model 1**: the momentum strategy and V7 share the account, with daily limits for the evaluation and the funded
phase. Read [MODEL1.md](MODEL1.md) first; momentum itself is explained in [MOMENTUM.md](MOMENTUM.md). TradingView is a separate path (`docs/RUNBOOK_TRADINGVIEW.md`); you do not need it here.

**V7 lost money in its most recent tests, and neither momentum nor model 1 has had a real fill yet, so this is for a practice account only.** V7 on TradingView, 1 Nov to
22 Dec 2026, sizes from the script's normal risk rules ($250 a trade), fees included, account loss limit off: entry at market -$1,942 (54 trades), one
limit order -$1,778 (43 trades), the ladder -$2,108 (84 fills). Nothing here is proven to make money; see "What is unproven".

Words used below: a *limit* is an order that waits at a price; the *ladder* is up to three such orders at different prices
for one trade; a *stop* is the order that closes a losing trade; *ET* and *CT* are New York and Chicago time.

## Once

Every command is typed into the app **Terminal** (Applications > Utilities), after going to the project folder (the one
that contains `gradlew`). For example, if it is in your home folder: `cd ~/futures-trading-algorithm`

1. Install Java 21 and Node 20 or newer (two free programs the engine and the dashboard run on).
2. Get a TopstepX API key ($29 a month) and save your login in `~/.topstep/credentials.properties`.
   Steps 1 and 2 click by click: [TOPSTEP_SETUP.md](TOPSTEP_SETUP.md), sections 1 to 3.
3. In the project folder, copy the practice settings:
   ```bash
   mkdir -p ~/topstep-trading
   cp config/profiles/practice.properties ~/topstep-trading/engine.properties
   ```
   Did you do this before model 1 existed? Then do it again, or the old strategy keeps trading alone. `live.strategy` in that file says which one trades.

These settings only accept an account that TopstepX itself reports as a practice account.

## Every trading day

1. VPN off, Mac plugged in, lid open. Do not run it on US holidays and early-close days: momentum skips them by itself, V7 does not.
2. Only for `live.strategy=V7`, skip it with model 1: **Gamma levels** (prices where option dealers' hedging is expected to slow or speed up the Nasdaq index), before
   09:30 ET. Optional: without them, that check passes every trade. If you have no paid data source, type in the numbers
   you read from a gamma chart (`+1` = net gamma positive, `-1` = negative):
   ```bash
   python3 tools/gex_fetch.py --enter NDX <index price> <MNQ price at that moment> <+1 or -1> <call wall> <put wall> <flip>
   ```
   Use `-` for a number you do not have. Other ways: [GEX_AND_TREND.md](GEX_AND_TREND.md).
3. **News**: the dates come by themselves. Only if you want forecasts used, save the weekly file yourself: [NEWS.md](NEWS.md).
4. **Start**, in two Terminal windows in the project folder:
   ```bash
   caffeinate -i ./gradlew :api-backend:bootRun      # window 1
   cd dashboard-frontend && npm install && npm run dev   # window 2
   ```
   Open http://localhost:3000, press **Start LIVE**, confirm. Loading takes a few minutes.
5. In window 1, read the block **V7 BOOT SUMMARY**. It must say `practice account: YES` and `strategy   COMBINED (model 1 ... 14/14 days of history`,
   with your phase, the profit so far and today's limits.
   Best started before 09:30 ET; started later, it decides from the next half hour on. A line
   `!! DATA MISSING for ...` names the checks that will do nothing today. `model` is listed as missing until you train one ([MODEL.md](MODEL.md)).

## What a trade looks like in window 1

Momentum writes one `[MOMENTUM]` line every half hour from 10:00 to 15:30 ET, then `LIVE Signal APPROVED`, one
`[LADDER] ... resting` and `[BRACKET] ... stop ...` when it trades: 5 contracts, no partial profit.
V7 writes `LIVE Signal APPROVED` when it finds a setup. `SKIPPED` means that the other one was first, or the day has ended.
`[COMBINED] DAILY WIN STOP` or `DAILY LOSS STOP` ends the day. The `ADVISOR` and three-line `[LADDER]` rows below appear only with `live.strategy=V7`:

| Line | Meaning |
|---|---|
| `LIVE Signal APPROVED` | a setup passed the strategy and the risk limits |
| `ADVISOR: x0.5 \| news: ... \| trend: ... \| orderflow: ... \| gex: ...` | what each check said; `x0.5` = half size, `skip` = no trade |
| `[LADDER] MNQ BUY 3 @ ... resting` (up to 3 lines) | the entry limits wait at the broker |
| `[BRACKET] LADDER MNQ LONG 3 @ avg ..., stop ...` | contracts filled, and their stop is in |
| `PARTIAL TP FILLED`, then `Stop moved to breakeven` | the first part took profit, the rest cannot lose more than costs and slippage |
| `closed for fills: news: ...` | the news pause cancelled entries that had not filled |

`LIVE Signal DENIED` or `Signal SKIPPED` gives the reason. Many days have no trade.

## Stop

| You want | Do |
|---|---|
| No new trades | **Pause** |
| Out of the open trade | **Flatten All** |
| Done for the day | **Stop**, then close window 1 |
| Emergency | **KILL SWITCH** |
| The dashboard does not answer | cancel all orders and close the position **in TopstepX** |

Then look at TopstepX: no position and no working orders. Closing the window alone does not close a trade.

## Order flow: check the direction first (V7 only)

Order flow (who is pushing harder, buyers or sellers) starts in `SHADOW`: it is logged and changes nothing. TopstepX does
not document whether its buy/sell flag means what we assume. Look for `aggressor check MNQ` in window 1. Only after 60% or more on two different days change
`advisor.orderflow.mode` to `ACTIVE` in `~/topstep-trading/engine.properties` and start again; if it says `INVERTED`, leave it. Steps: [ORDER_FLOW.md](ORDER_FLOW.md).

## Limits you must know

- **If the Mac or the internet dies while entry limits rest, one can fill at Topstep with no stop**, because the program
  places the stop after the fill. Open TopstepX (phone works) at once: cancel the orders, or set a stop by hand.
- Fills are noticed about every 2 seconds, so even normally a new fill is without its stop for a few seconds.
- **A restart sets the maximum-loss measurement back to zero**, and with `live.strategy=V7` the daily loss count too. Topstep keeps
  counting. Model 1 remembers its day and its phase ([MODEL1.md](MODEL1.md), "Restart").
- Do not trade the same account by hand while it runs.

## What is unproven

- That model 1 passes an evaluation: it has never traded, and its limits work once a minute and before fees.
- That momentum makes money: [MOMENTUM.md](MOMENTUM.md), "What is unproven".
- That V7 makes money. The TradingView tests above lost money in all three entry styles. The repo's own data is one week,
  far too little. Buy history and run the [backtest](BACKTEST.md) before trusting it with anything but a practice account.
- That the news, trend, gamma and order-flow checks help. They can only skip a trade, shrink it or take profit earlier.
- Real TopstepX behaviour. All tests use a fake broker on the build machine. Watch the first trades from start to finish.
- The Lucid copier is **off**. Read [LUCID_FOLLOWER.md](LUCID_FOLLOWER.md) and get Topstep's and Lucid's written answers before using it.
