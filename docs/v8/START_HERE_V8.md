# Start here, V8: two accounts, one engine (Mac, Topstep practice accounts)

V8 runs **two of your Topstep accounts from one engine on your Mac, through one TopstepX login**: account **A** keeps
trading model 1 (momentum + V7, up to 5 MNQ, [MM](../v7/MODEL1.md)) and account **B** runs the new Tri-Session Scalp
([TSS](TSS.md)), which starts in **SHADOW**: it books what it would have done and sends nothing. Between the two sits the
**hedge interlock**: the engine never opens a position on one account against the other (Topstep forbids that across your
own accounts), and it watches every other account under your login too, in case you trade one by hand.

Everything from [docs/v7/START_HERE.md](../v7/START_HERE.md) still applies (install, credentials, VPN off, the daily
routine, Stop). This page adds what is new. **Nothing here is proven to make money**: TSS's own page says why its backtest
proves nothing, and model 1 has not had a real fill yet. Practice accounts only, until you decide otherwise with the switch
in section 5.

## 1. What you need

- Two practice accounts under the **same** TopstepX login. Their names start with `PRAC`. You find them in TopstepX
  under Accounts; the engine accepts the exact name or the number.
- The API key you already have. One key, one login, both accounts.
- Java 21, Node 20 or newer, the repo on your Mac, as before.

## 2. Credentials file: nothing new, one line to check

`~/.topstep/credentials.properties` stays as it is ([TOPSTEP_SETUP.md](../v7/TOPSTEP_SETUP.md)). Its `accountId` is
**not used** once `accounts.keys` is set (next section): the accounts come from `engine.properties`. Leave the line in,
the single-account engine still reads it.

## 3. The `accounts.*` keys in `~/topstep-trading/engine.properties`

Add these lines to your `engine.properties` (keep everything that is there; `live.strategy` is ignored once
`accounts.keys` is set):

```
# V8: the accounts this engine runs. Without this line the engine runs one account exactly as before.
accounts.keys=A,B
accounts.A.id=<name or number of practice account 1>
accounts.A.strategy=MM          # model 1: momentum + V7, one position at a time
accounts.A.phase=EVAL           # EVAL or FUNDED, as account.phase before
accounts.A.path=STANDARD        # payout tracker only: STANDARD (5 x $150 days) or CONSISTENCY (3 days, 40%)
accounts.A.class=PRACTICE       # PRACTICE | COMBINE | XFA; see section 5
accounts.A.enabled=true
accounts.B.id=<name or number of practice account 2>
accounts.B.strategy=TSS
accounts.B.phase=EVAL
accounts.B.path=CONSISTENCY
accounts.B.class=PRACTICE
accounts.B.enabled=true

# TSS starts in SHADOW (books, sends nothing). LIVE only after section 4.
tss.mode=SHADOW
```

Other V8 lines, all with defaults you can leave alone: `hedge.groups=MNQ,NQ;MES,ES`, `hedge.reconcileSeconds=30`,
`hedge.autoFlatten=true`, `hedge.window.MM=10:00-15:30`, `payout.winningDayDollars=150`, `payout.requestCap=5000`;
the `tss.*` keys are in [TSS.md](TSS.md). `combined.*` keep applying to the MM account.

The start **stops with a clear error** when two accounts have the same id, a value is misspelt, every account is `NONE`,
both accounts are `MM` (model 1's V7 stack runs on one account per engine), an id is not under your login, a name says
`PRAC` but the class says `COMBINE` (or the reverse), or an account is not a simulated account.

## 4. The practice-first sequence

1. **Two practice accounts, as above.** Start the engine as before (window 1 `caffeinate -i ./gradlew :api-backend:bootRun`,
   window 2 `cd dashboard-frontend && npm install && npm run dev`, http://localhost:3000, **Start LIVE**). The dashboard
   lands on **Accounts** when `accounts.keys` names more than one account.
2. In window 1, read, in this order:
   - `[FLEET] accounts: A=MM EVAL STANDARD PRACTICE id ****xxxx; B=TSS ...` and
     `✓ Every account id verified (2)`: both accounts passed the practice guard;
   - `✓ Fleet reconcile started (hedge interlock: groups MNQ,NQ;MES,ES, reconcile every 30 s ...)`;
   - two boot summaries, one per account: A says `strategy   COMBINED (model 1 ...`, B says `strategy   TSS (20 MNQ ...
     mode SHADOW ...)` and `[LIVE] account B runs TSS only: no V7 stack, MNQ candles only`;
   - `✓ FLEET ENGINE STARTED - 2 account(s) trading, 0 watched`.
3. **TSS in SHADOW for at least 10 trading days.** Every evening compare `~/topstep-trading/tss.B.trades.csv` (one line a
   trade, `SHADOW` in the first column) and the TSS tile on the dashboard with what MNQ did at 20:00-20:45 and 03:00-03:45
   ET. The fills are the backtest's pessimistic rules; if the shadow results look nothing like what you would have got, stop
   here and say so. Nothing was sent, nothing can be lost.
4. **Then `tss.mode=LIVE`** in `engine.properties` and start again. Switching the mode drops the shadow day and phase
   (`[TSS] tss.mode changed from SHADOW to LIVE: the saved day and phase are dropped`). B's boot line now says `mode LIVE`,
   and the first `[TSS] LIVE ... -> LONG 20 MNQ` line is followed by `LIVE Signal APPROVED` and a `[LADDER]` line, as with
   momentum. The TSS account has its own limits: the $2,000 maximum loss and the `tss.*` day limits; model 1's $1,000 day
   belongs to account A alone.
5. **Combine or Express Funded accounts, only when you flip the switch yourself** (section 5). Practice first, every time
   you change anything in this file.

## 5. The dashboard controls, what each one does

**Accounts view, header**

| Control | What it does |
|---|---|
| Engine chip | RUNNING / PAUSED / STOPPED and the mode; "controls read-only" while `live.enabled=false` |
| Hedge interlock light | green = reconciled within 60 s and no block in the last hour; amber = blocks today or the ledger not fresh; red = a hedge was detected, entries are paused until you press **Acknowledge** |
| **Account access** | *Practice only* (default) or *Practice + eval/funded*. Widening is three steps: it lists the accounts whose class is COMBINE or XFA, you type the name of one configured account, you confirm. It writes `topstep.allowedAccounts=SIMULATED` to `~/topstep-trading/accounts.json`, is logged, and **takes effect at the next engine start**. Narrowing back to *Practice only* is one click and applies at once. This is the one place where your click is the authorisation to trade a real evaluation or funded account; the engine never widens it by itself, and a Live Funded account (`simulated=false`) is refused whatever this says. |
| **Pause all / Resume all** | pauses every enabled account (no new entries, exits still work, the interlock keeps watching) |
| **Kill switch** | the engine's kill switch as before: flatten everything, stop |

**Account cards** (one per account): strategy badge with LIVE/SHADOW, phase and path, balance, phase progress to $3,000,
MLL floor and room, today's P&L with the room to the day's limits, the open position, working orders, status, the last
decision line. An MM account is matched with TopstepX every minute while flat: profit after fees, your own trades included
("by hand" under today's P&L). Until then, and on TSS, numbers are gross of commissions.

| Control | What it does |
|---|---|
| **Assign…** | change strategy (MM / TSS / NONE), phase, payout path, account class, enabled. Strategy and phase need a **flat** account with no working orders; otherwise the engine answers "must be flat" and the dialog offers **Flatten, then switch**. A strategy change takes effect at the next 5-second tick, never mid-order: that account's engine is stopped and started again with the new strategy, its phase at $0 and a fresh state file (the old one is kept as `<file>.<time>.bak`). Mode (LIVE/SHADOW) is `tss.mode` in the file, not here. |
| **Pause / Resume** | this account only |
| **Flatten** | closes this account's position and cancels its entries |
| **Kill** | Flatten, then disable the account |

**Hedge interlock panel**: every account under your login (also the ones the engine does not run), the events timeline
(`HEDGE_BLOCK` = an entry was skipped, `STALE` = the ledger was not fresh, `SAME_SIDE` = allowed and noted,
`HEDGE_DETECTED` / `AUTO_FLATTEN` = something slipped through and the engine closed its side, `ACK` = you acknowledged),
the settings read-out, and **Acknowledge** when red.

**Payout tracker**: informational, per account: winning days or traded days, best day share, max request, MLL floor.
**Mark payout taken** with the amount after you took one in TopstepX; the engine cannot see payouts.

**Strategy tiles**: MM and TSS, with today's decisions (MM one line per half hour, TSS one per leg), the legs (blocked ones
in amber), TSS's shadow results, and the window clock.

**Change log**: who changed what, when (`~/topstep-trading/account_changes.log`).

## 6. How to stop everything

| You want | Do |
|---|---|
| No new trades anywhere | **Pause all** |
| Out of one account's trade | that card's **Flatten** |
| Out of everything | **Kill switch** (header), or **Stop** on the Overview tab |
| Done for the day | **Stop**, then close window 1 |
| The dashboard does not answer | cancel all orders and close every position **in TopstepX**, both accounts |

Then look at TopstepX, both accounts: no position and no working orders. Closing the window alone does not close a trade.
**Stop** flattens both accounts, stops both strategies, stops the interlock's reconcile and logs the login out.

## 7. Files in `~/topstep-trading` since V8

| File | Holds |
|---|---|
| `accounts.json` | the live assignment from the dashboard and the access policy; wins over `engine.properties` |
| `account_changes.log` | every change, one line |
| `combined.A.state` | model 1's day and phase on A (your old `combined.state` is renamed to this once) |
| `tss.B.state`, `tss-phase.B.state`, `tss.B.trades.csv` | TSS's day, its phase, its trades (SHADOW or LIVE in the first column) |
| `engine-orders.A.txt`, `engine-orders.B.txt`, `trade_journal.A.json`, `trade_journal.B.json` | per account, as before per engine |
| `payout.A.state`, `payout.B.state` | the payout trackers |

## 8. Know this

- **Do not trade MNQ by hand on either account while the engine runs.** On a third account the engine notices within
  30 seconds, closes its own opposing side and pauses every entry until you acknowledge; on A or B it treats the position as
  its own. What you made by hand while the engine was off, or closed since, counts for MM's limits and its way to $3,000
  (docs/v7/MODEL1.md, "Trades you make by hand").
- The interlock blocks entries when its view of your accounts is older than 60 seconds (two missed reads): fail closed. Exits
  are never blocked.
- One login, one market-data poll: the TSS account's engine reads the same candles as model 1's. If window 1 says
  `Subscribed a second listener to MNQ (shared poll, ... candles replayed)`, that is it working.
- Model 1's V7 stack runs on one account per engine: `MM` on both A and B is refused at the start.
