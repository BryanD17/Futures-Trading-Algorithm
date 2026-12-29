# V8: two strategies, two accounts, one engine, one dashboard

Status: specification, fixed Dec 28 2026 before any code. Implementers follow it; deviations go in a "Deviations" section at the end of this file, with the reason.

## 0. The decision: one trader, two accounts

**One Topstep trader login (Bryan), two 50K accounts under it, one engine on his computer, one API key.** Not two traders.

Why, from Topstep's published rules (help.topstep.com, read Dec 28 2026):

- A trader may run several Express Funded Accounts at once (Topstep says up to five), so two accounts under one login is the normal case.
- "Trading on behalf of others" and "single & multi-user hedging" are both listed as Prohibited Conduct. A second person's account run by Bryan's engine is trading on behalf of others, and opposing positions across the two logins would be multi-user hedging, which Topstep ties to CME Rule 534 ("alone or in concert with any other persons"). Two logins make the hedging problem worse, not better.
- Hedging is tracked at the trader level and is prohibited across a trader's own accounts too, "even if the overlap is brief or unintentional", for the same or a correlated product (MNQ/NQ, MES/ES). Practice accounts are exempt, which is where this is tested first.
- The API rules: orders only from the trader's own computer, no Live Funded accounts, one subscription per login. One engine with two account ids fits; two logins would need two subscriptions and two machines.

So the engine gets a **hedge interlock** (section 3) that makes an opposing position between the two accounts impossible from its side, and the dashboard gets the controls to assign strategies to accounts.

## 1. Names

| Term | Meaning |
|---|---|
| **MM** (Momentum Mix) | Model 1 as it exists: momentum + ICT/V7, one position at a time, 5 MNQ, $550 per trade. `strategy=MM` is an alias of today's `COMBINED`. |
| **TSS** (Tri-Session Scalp) | New. Session-open legs on MNQ, fixed target and stop. Section 4. |
| Account key | Short name in config, `A` and `B`. Each maps to one TopstepX account id. |
| Fleet | All accounts the engine controls plus any other account visible under the same login (for the interlock only). |

## 2. Accounts and routing

### 2.1 Config (engine.properties)

```
accounts.keys=A,B
accounts.A.id=PRAC-V2-...        # TopstepX account name or numeric id, resolved like accountId today
accounts.A.strategy=MM           # MM | TSS | NONE
accounts.A.phase=EVAL            # EVAL | FUNDED
accounts.A.path=STANDARD         # STANDARD | CONSISTENCY (payout path; only informs the tracker + funded day limits)
accounts.A.enabled=true
accounts.B.id=PRAC-V2-...
accounts.B.strategy=TSS
accounts.B.phase=EVAL
accounts.B.path=CONSISTENCY
accounts.B.enabled=true
```

Backward compatibility: when `accounts.keys` is absent, the engine builds one account `A` from today's `accountId` + `live.strategy` + `account.phase`. `live.strategy=COMBINED` maps to `MM`. Nothing changes for an existing single-account setup.

Validation at boot (stop with a clear error): duplicate ids, unknown strategy, both accounts `NONE`, an id that `TopstepAccountGuard` refuses, two accounts with the same id.

### 2.2 Runtime state, persisted

`~/topstep-trading/accounts.json` holds the live assignment and overrides the properties file:

```json
{"version":1,"accounts":{"A":{"strategy":"MM","phase":"EVAL","path":"STANDARD","enabled":true,"paused":false},
                          "B":{"strategy":"TSS","phase":"EVAL","path":"CONSISTENCY","enabled":true,"paused":false}},
 "updatedAt":"2026-12-29T14:05:00Z","updatedBy":"dashboard"}
```

Per-account strategy state files: `combined.A.state`, `tss.B.state`, etc. (today's `combined.state` is read as `combined.A.state` once, then renamed).

### 2.3 One connector, N accounts

`TopstepConnector` already takes an `accountId` and puts it on every order. Refactor minimal: a connector per account key sharing one `TopstepSession` (login, token, market-data hub). Market data is subscribed once. Each account has its own `LiveRiskPath` / limits object and its own strategy instance. Account A's thread never calls account B's objects; the only shared mutable thing is the `FleetLedger` (3.1), which is thread-safe.

### 2.4 Changing an assignment

`PATCH /api/accounts/{key}` with any of `strategy`, `phase`, `path`, `enabled`, `paused`.

- `strategy` or `phase` change is accepted only when the account is **flat with no working orders**. Otherwise 409 with the reason, and the dashboard offers "flatten, then switch".
- A strategy change resets that account's phase profit to $0 and starts a fresh state file (same as today's phase switch).
- Every change is appended to `~/topstep-trading/account_changes.log` (time, who, before, after) and shown in the dashboard's change log.
- A change takes effect on the next decision tick, never mid-order.

### 2.5 Account class: practice, eval (Combine) or funded (XFA)

Each account carries `accounts.<key>.class = PRACTICE | COMBINE | XFA` (default `PRACTICE`). It is informational for the trackers and **decides which guard policy the engine needs**:

- `PRACTICE` accounts trade under today's default `topstep.allowedAccounts=PRACTICE`.
- `COMBINE` and `XFA` accounts need `topstep.allowedAccounts=SIMULATED`. Topstep allows API trading on these because they are simulated; it never allows it on a Live Funded account, and `TopstepAccountGuard` keeps refusing anything with `simulated=false` whatever the setting says.
- Boot stops with a clear error when an account's class needs `SIMULATED` and the policy is `PRACTICE`, and when the API reports an account whose name/flags don't match its declared class (a Combine id declared PRACTICE, or the reverse).

**Dashboard control (section 7, Fleet header → "Account access"):** a switch between *Practice only* and *Practice + eval/funded (Combine, XFA)*. Turning eval/funded on is a three-step action: it shows which configured accounts become tradeable, requires the operator to type the account's name, and then writes `topstep.allowedAccounts=SIMULATED` to `~/topstep-trading/accounts.json` (overriding the properties file like every other runtime setting) and logs the change. It takes effect at the next engine start, never while running: the dashboard says so and offers "Stop engine now". Turning it off is one step and takes effect immediately for new entries. Per-account `class` is set in the Assign dialog next to phase and path. The API: `GET/PATCH /api/fleet/access` → `{policy:'PRACTICE'|'SIMULATED', effectiveAtRestart:boolean, accountsAffected:[key]}`, and `class` on `AccountView` and in the PATCH body.

This is the one place the owner's explicit click is the authorisation to trade a real evaluation or funded account; the engine never widens the policy by itself.

## 3. Hedge interlock

### 3.1 FleetLedger

One object. Holds, per account id visible under the login: open position (symbol root, side, qty, avg price, since), working entry orders (side, qty, symbol, since), last reconcile time, source (`fill` or `api`).

- Updated synchronously from every fill and order event the engine produces.
- Reconciled against `POST /api/Position/searchOpen` and `Order/searchOpen` for **every** account under the login every 30 s (configurable `hedge.reconcileSeconds`), including accounts the engine does not trade, because Bryan may trade one by hand.
- Correlation groups (`hedge.groups`): `MNQ,NQ` and `MES,ES` by default. Opposite sides inside a group are a hedge.

### 3.2 Entry check (fail closed)

Before any entry order (market or limit) on account X, side S, root R:

1. Ledger not reconciled within `2 × reconcileSeconds` → **BLOCK** ("ledger stale").
2. Any other account holds a position in R's group on the opposite side → **BLOCK** ("would hedge against {account}").
3. Any other account has a working entry order in R's group on the opposite side → **BLOCK** ("opposing entry working on {account}").
4. Any other account holds the same side: allowed (not a hedge), but logged as `SAME_SIDE`.

A block is not an error: the strategy skips that signal (TSS: that leg; MM: that half hour), writes `HEDGE_BLOCK` telemetry with both accounts, and the dashboard shows it. Exits are never blocked.

### 3.3 Detected hedge (something slipped through: manual trade, copier, glitch)

If a reconcile ever shows opposing positions in one group across accounts: within the same tick, flatten the **engine-managed** position(s) involved (`hedge.autoFlatten=true`, default), raise a `HEDGE_DETECTED` alert (dashboard banner + log), and pause new entries on every engine account until an operator presses "Acknowledge" in the dashboard. Topstep gives a short window on a first offence; the engine does not rely on it.

### 3.4 Time separation (defence in depth)

Each strategy has an operating window; the interlock also refuses entries outside it. Defaults: MM 10:00–15:30 ET (its own rule), TSS 20:00–20:45, 03:00–03:45 ET. TSS's London-close window (10:45–11:15 ET) is **off by default** when any account runs MM, because it overlaps MM's hours. `tss.windows` can turn it on; the interlock still applies.

## 4. TSS strategy (Tri-Session Scalp)

Rules as tested on Dec 28 (project doc `session_legs_test_2026-12-28.md`), parameterised:

| Key | Default | Meaning |
|---|---|---|
| `tss.windows` | `ASIA_OPEN,LONDON_OPEN` | of `ASIA_OPEN` (20:00 ET), `LONDON_OPEN` (03:00), `LONDON_CLOSE` (10:45), `NY_AM` (09:30), `NY_PM_CLOSE` (15:30) |
| `tss.legsPerWindow` | 3 | 15-minute legs from the window start |
| `tss.direction` | `WINDOW_TREND` | sign(close of the leg's first 5m candle − open of the window's first candle); alternative `TWO_CANDLE` |
| `tss.contracts` | 20 | MNQ |
| `tss.targetPoints` | 10.42 | $250 at 12 MNQ; scales with contracts (`tss.targetDollars=250` is the primary key, points derived) |
| `tss.stopPoints` | 41.67 | `tss.stopDollars=1000` primary |
| `tss.maxDailyProfit` | 1500 | day ends; same semantics as `momentum.maxDailyProfit` |
| `tss.stopAfterLosses` | 1 | TSS stops for the day after this many stop-outs (0 = never) |
| `tss.maxHoldMinutes` | 0 | 0 = hold to target/stop; flat by 16:10 ET at the latest |

Entry: market at the close of the leg's first 5m candle (the engine's 30-second poll is fine), bracket at once (stop and target as one OCO). One position at a time per account. A leg whose entry would be blocked by the interlock or whose account day has ended is skipped, never deferred.

Account limits for a TSS account: the account's own MLL ($2,000, real-time, open P&L included, tracked by `LiveRiskPath`), `tss.maxDailyProfit`, `tss.stopAfterLosses`. A `tss.maxDailyLoss` key exists (default 0 = off) and, when set, ends the day like `combined.eval.maxDailyLoss`. The EVAL/FUNDED phase logic (target $3,000, consistency 55% in eval) is shared with MM through a generalised `PhaseTracker` extracted from `CombinedLimits`.

TSS ships **shadow-capable**: `accounts.B.strategy=TSS` with `tss.mode=SHADOW` logs every would-be trade and its simulated result (same fill rules as the backtest: stop and target in one candle = stop) without sending orders. `tss.mode=LIVE` sends them. Default `SHADOW`.

## 5. Payout tracker

Per account, from booked trading days (Topstep day, 17:00 CT roll, day locks 16:00 CT for payouts):

- **Standard path**: count of days with net P&L ≥ $150 since the last payout (`winningDays/5`), balance, max request = min(50% balance, cap).
- **Consistency path**: traded days since last payout (`/3`), best day ÷ net profit (must be ≤ 40%), max request = min(50% balance, cap).
- MLL floor: trails the highest end-of-day balance, locks at $0 once reached, set to $0 after a payout (operator marks "payout taken" in the dashboard; the engine cannot see payouts).
- All of it is **informational**; the engine's own limits are the ones in sections 2–4. The tracker is gross of commissions, as the rest of the engine, and says so on screen.

## 6. API (api-backend)

| Method, path | Body / result |
|---|---|
| `GET /api/accounts` | list of `AccountView` |
| `GET /api/accounts/{key}` | one `AccountView` |
| `PATCH /api/accounts/{key}` | `{strategy?, phase?, path?, accountClass?, enabled?, paused?}` → 200 `AccountView`, 409 `{reason}` when not flat |
| `GET /api/fleet/access`, `PATCH /api/fleet/access` | `{policy, effectiveAtRestart, accountsAffected}`; PATCH body `{policy, confirmAccountName}` (section 2.5) |
| `POST /api/accounts/{key}/flatten` | closes that account's position and cancels its orders |
| `POST /api/accounts/{key}/payout-taken` | `{amount}` → tracker resets, MLL to $0 |
| `GET /api/hedge/status` | `HedgeStatus` |
| `GET /api/hedge/events?limit=` | recent `HedgeEvent`s |
| `POST /api/hedge/acknowledge` | clears a `HEDGE_DETECTED` pause |
| `GET /api/changes?limit=` | account change log |
| WS `/ws/stream` | existing stream gains `accounts`, `hedge` frames every tick |

```ts
type StrategyKind = 'MM' | 'TSS' | 'NONE';
interface AccountView {
  key: string; id: string; displayName: string; strategy: StrategyKind; mode: 'LIVE'|'SHADOW';
  phase: 'EVAL'|'FUNDED'; path: 'STANDARD'|'CONSISTENCY'; accountClass: 'PRACTICE'|'COMBINE'|'XFA'; enabled: boolean; paused: boolean;
  balance: number; phaseProfit: number; todayPnl: number; openPnl: number;
  mllFloor: number; roomToMll: number; dayLossRoom: number | null; dayWinRoom: number | null;
  position: { symbol: string; side: 'LONG'|'SHORT'; qty: number; avgPrice: number; since: string } | null;
  workingOrders: number; status: 'TRADING'|'FLAT'|'DAY_ENDED_WIN'|'DAY_ENDED_LOSS'|'PHASE_DONE'|'BLOWN'|'PAUSED'|'DISABLED';
  payout: { winningDays: number; tradedDays: number; bestDay: number; netSinceReset: number; consistencyPct: number | null; eligible: boolean; maxRequest: number };
  lastDecision: { at: string; text: string } | null;
}
interface HedgeStatus { ledgerAgeSeconds: number; stale: boolean; detected: boolean; pausedForHedge: boolean;
  positions: { accountId: string; managed: boolean; root: string; side: 'LONG'|'SHORT'; qty: number }[];
  blocksToday: number; lastEvent: HedgeEvent | null; }
interface HedgeEvent { at: string; kind: 'HEDGE_BLOCK'|'HEDGE_DETECTED'|'SAME_SIDE'|'STALE'|'AUTO_FLATTEN'|'ACK';
  account: string; otherAccount: string | null; root: string; side: string; text: string; }
```

All control endpoints keep today's 403 when `live.enabled=false` and 409 when the engine refuses.

## 7. Dashboard

New top-level view **Accounts** (default landing when `accounts.keys` has more than one key). Design artifact: "LucidICT Fleet Dashboard" (Claude Design, Dec 28). Screens:

1. **Fleet header**: global kill switch, the Account access switch (section 2.5: Practice only / Practice + eval & funded), engine mode, hedge interlock light (green = reconciled < 60 s and no block in the last hour; amber = blocks today; red = hedge detected / paused), last reconcile age.
2. **Account cards** (one per account): strategy badge (MM / TSS / NONE) with LIVE/SHADOW tag, phase and path chips, balance and phase progress bar to $3,000, MLL floor with room, today's P&L with room to the day's win and loss limits, open position (side, qty, entry, open P&L, since), status, last decision line, per-account Pause / Flatten / Kill.
3. **Assign strategy** dialog: pick strategy, phase, path; shows "account must be flat" state and the interlock consequence ("both accounts will trade MNQ; TSS London close stays off"). Two-step confirm. Writes the change log.
4. **Hedge interlock panel**: ledger table (every account under the login, managed or not), blocks and events timeline, Acknowledge button when red, settings read-out (groups, reconcile seconds, auto-flatten).
5. **Payout tracker** per account: path-specific checklist (5 × $150 days, or 3 days + 40%), progress, max request, "Payout taken" button with amount.
6. **Strategy tiles**: MM and TSS each with today's decisions, trades, shadow results (TSS), and the operating-window clock (which window is live now, ET and CT).
7. **Change log**: who changed what, when.

Design rules: dark trading-desk theme consistent with the existing dashboard (`Overview.css` tokens), AA contrast, keyboard operable dialogs, every destructive control two-step, every number shows gross/net and the time it was computed, mobile layout stacks cards (Bryan checks it from his phone).

## 8. Safety invariants (tests must cover)

1. Two accounts can never hold opposite MNQ/NQ (or MES/ES) positions through the engine: unit test with a scripted ledger; integration test with the mock connector running MM and TSS together over the parity week.
2. A stale ledger blocks entries and never blocks exits.
3. A strategy change on a non-flat account is refused.
4. Single-account config still boots and behaves byte-for-byte as before (golden `parity/java_signals.csv` unchanged; CI checks the hash).
5. TSS in SHADOW sends no order (mock connector asserts zero `placeOrder` calls).
6. `TopstepAccountGuard` runs for every account id; one refused id stops the boot.
7. The practice-only default stays. Nothing in V8 changes `topstep.allowedAccounts`.

## 9. Delivery

Branches off `Main`, PRs with CI green, merged in this order:

1. `feat/v8-01-fleet-core`: AccountRegistry, FleetLedger, HedgeInterlock, PhaseTracker extraction, per-account state files, API endpoints with mock data where the runner is not wired yet, docs.
2. `feat/v8-02-tss`: TSS strategy, config keys, shadow mode, tests, `docs/v8/TSS.md`.
3. `feat/v8-03-dashboard`: the Accounts view and panels against the API contract above (mocked server for dev), tests.
4. `feat/v8-04-wire`: LiveEngineRunner runs N accounts, routing, telemetry, START_HERE and TOPSTEP_SETUP updates, end-to-end mock test.

Owner steps after merge are listed in `docs/v8/START_HERE_V8.md` (written in PR 4): credentials file gains the second account id, `accounts.*` keys, run on two practice accounts first, TSS in SHADOW for at least 10 trading days, then `tss.mode=LIVE`, then Combine accounts only when Bryan switches `topstep.allowedAccounts=SIMULATED` himself.

## Deviations

### PR 1, `feat/v8-01-fleet-core`, Dec 28 2026 ([FLEET_CORE.md](FLEET_CORE.md))

1. **`combined.state` is not renamed by the single-account runner yet.** `PhaseTracker.migrateLegacy` does the one-time
   rename to `combined.A.state`, but `LiveEngineRunner` keeps writing `combined.state` until PR 4 runs N accounts.
   Reason: invariant 4 (the single-account engine behaves byte-for-byte as before; `LiveCombinedTest` and
   `TopstepEndToEndTest` pin the file name) and the rule that PR 1 keeps runner edits minimal.
2. **The fleet-wide reconcile loop is built but not started in PR 1.** `Fleet.startReconcile(connector::fetchFleetSnapshots)`
   and `TopstepConnector.fetchFleetSnapshots()` exist; PR 4 starts the loop with the N-account connector layer. Until
   then only the engine's own account view reaches the ledger and the interlock reports `stale`. No strategy calls the
   gate in PR 1, so nothing is blocked that was not blocked before.
3. **`accounts.json` has an `access` object** (`{"access":{"allowedAccounts":"SIMULATED"}}`) for the 2.5 override; section
   2.2 showed the file before 2.5 existed.
4. **Additive fields.** `AccountView` gains `computedAt`, `gross: true` and more under `payout` (`daysNeeded`, `path`,
   `mllLocked`, `lastPayoutAt`, `note`); `HedgeStatus` gains `settings` and each position row an `account` (the key, or
   the API name for an account the engine does not run); `/api/fleet/access` gains `effectiveNow`. Nothing of the
   contract is renamed or removed.
5. **WebSocket frames are separate messages**: after every `account_update` the stream sends `{"type":"accounts",...}`
   and `{"type":"hedge",...}` (section 6 says "frames", not where).
6. **An entry outside the strategy's operating window (3.4) is a `HEDGE_BLOCK` event** with the text "outside the MM
   operating window ..."; no new event kind was added to the contract.
7. **Payout "max request" uses the profit above the starting balance**, not the raw balance: for an Express Funded
   account (starts at $0) the two are the same; for a 50K practice or Combine "50% of the balance" would be $25,000,
   which is not what Topstep pays. Keys `payout.winningDayDollars`, `payout.requestCap` (5000), `payout.maxLossLimit`
   (2000) were added; section 5 named no keys.
8. **The end-of-phase message names the account's own phase key** (`set accounts.B.phase=FUNDED`) for registry
   accounts; the single-account path keeps `set account.phase=FUNDED`.
9. **Widening the access policy at runtime** is recorded in `accounts.json` and applied at the next start by
   `AccountAccess`: the `SIMULATED` override counts only when it was in the file when the registry loaded; a `PRACTICE`
   override counts at once. The properties file alone still works exactly as before V8.

### PR 2 (`feat/v8-02-tss`), 28 Dec 2026

1. **`tss.targetDollars` defaults to 500 and `tss.stopDollars` to 1667**, not 250 / 1000. The table's 250 / 1000 are the
   figures of the 12-contract test (10.42 / 41.67 points); the default `tss.contracts=20` and the boot line agreed for the
   PR ("target $500 / stop $1,667 a trade") describe the 20-contract configuration that produced the 2026 month-by-month
   result. At 20 contracts the points are 12.5 and 41.75 (tick-rounded, $1,670 at the stop). Dollars stay the primary keys.
2. **`tss.targetPoints` and `tss.stopPoints` are not keys.** They are derived from the dollars and the contracts and printed
   in the boot summary; two ways to set the same distance would let them disagree.
3. **LIVE on the single-account runner refuses to start when one stop risks more than the account's daily loss limit**
   ($1,000 in `RiskLimits.topstep50k`), with the reason. The spec gives a TSS account only the MLL and the `tss.*` limits;
   that needs the per-account `LiveRiskPath` of PR 4. Until then the runner's DLL stands, and a $1,670 stop could never pass
   its risk engine, so the start fails loudly instead of every entry failing quietly. SHADOW is unaffected.
4. **The R:R floor is 0 for a LIVE TSS account** (`TssConfig.riskLimits`): the target is smaller than the stop by design;
   the engine's other checks (DLL, MLL, contract caps, 14:45 CT block, news pause) stay.
5. **No leg decides at or after 16:00 ET** (a trade opened at 16:05 would be closed at 16:10), and the 16:10 flat and this
   rule apply between 16:00 and 18:00 only: 20:00 belongs to the next trading day.
6. **"Stop-outs" in `tss.stopAfterLosses` are losing trades of any size**, including a loss at the 16:10 flat or the maximum
   hold; in LIVE the engine does not say which order closed a trade, only what it booked.
7. **Weekends and US exchange holidays / early-close days have no legs**, as in MOMENTUM; the Asia window on the evening
   before a holiday belongs to that holiday's trading day and is skipped.
8. **Phase accounting lives in `TssPhaseState` behind `TssPhaseTracker`** (target $3,000, consistency 55% informational),
   persisted inside `tss.<key>.state` under `phase.*`; PR 4 swaps in the fleet core's `PhaseTracker`. The entry gate is the
   local `TssEntryGate` (`allow(accountKey, root, side)`), default allow; PR 4 adapts `EntryGate` to it.
9. **An open trade at the last stop whose result is unknown at the restart ends the day** (`UNKNOWN RESULT`), like
   COMBINED; in SHADOW too, because the candles in between were not seen. Switching `tss.mode` drops the saved day and
   phase: shadow dollars are not real ones.

### Dashboard (PR 3, `feat/v8-03-dashboard`, Dec 28 2026)

1. **Optional feed `GET /api/strategies/today` → `StrategyDay[]`** (shape in `dashboard-frontend/src/types/fleet.ts`). Reason: section 7.6 asks the strategy tiles for today's decisions, trades/legs and TSS shadow results, and no endpoint in section 6 carries them (`AccountView.lastDecision` is one line per account). The dashboard reads the feed when present and, on 404, falls back to each account's `lastDecision` plus the `HEDGE_BLOCK` events and says so on the tile. The Java side may add the endpoint in PR 4 or later; nothing breaks without it.
2. **Optional `HedgeStatus.settings` `{groups: string[][], reconcileSeconds, autoFlatten}`.** Reason: section 7.4 asks the panel for a settings read-out and `HedgeStatus` in section 6 has no settings. Optional field; the panel shows the spec defaults marked "engine did not report" when absent.
3. **`ChangeLogEntry.before/after` are flat `Record<string, string|number|boolean|null>` maps**, not `Partial<AccountAssignment>`. Reason: the log also records the access-policy change (section 2.5, `account: "fleet"`, field `policy`) and payout-taken (`payout`, `mllFloor`); the engine writes "before, after" and the dashboard renders whatever fields it gets.
4. **Mode is read-only in the Assign dialog.** Reason: `mode` (LIVE/SHADOW) is `tss.mode` in `engine.properties` (section 4) and is not in the PATCH body of section 6. The dialog shows it next to phase and path with that note. If the engine later accepts `mode` in the PATCH, it is a one-line change.
5. **Per-account Kill = `POST …/flatten` followed by `PATCH {enabled:false, paused:true}`.** Reason: section 7.2 lists a per-account Kill and section 6 has no dedicated endpoint; this composition is what "kill" means for one account without stopping the engine. The fleet-wide Kill switch uses the existing `POST /api/control/killswitch`.
6. **Pause all = `PATCH {paused:true}` on every enabled account**, not `POST /api/control/pause`. Reason: the engine-level pause pauses the loop for everything including the interlock reconcile; account-level pause keeps the ledger live and is reversible per account.
7. **WS frames: both wire shapes accepted.** Section 6 says the stream "gains `accounts`, `hedge` frames"; the dashboard accepts them inline on the existing `account_update` frame (`{..., accounts: [...], hedge: {...}}`) and as separate `{type:'accounts', accounts}` / `{type:'hedge', hedge | status}` frames. The Java side can pick either; inline on the existing one-second broadcast is the smaller change.
8. **Access confirm name when nothing is affected.** `PATCH /api/fleet/access {policy:'SIMULATED'}` with no COMBINE/XFA account configured: the mock (and the dialog) accept any configured account's name or id, so the operator can widen the policy first and set classes afterwards. The engine should do the same rather than refuse with no way forward.
9. **Interlock light, amber reading.** Section 7.1 gives "green = reconciled < 60 s and no block in the last hour; amber = blocks today". A block earlier today but more than an hour ago is amber (the stricter reading), as is a ledger not reconciled within 60 s that is not yet `stale`.

### PR 4 (`feat/v8-04-wire`), Dec 28 2026 ([START_HERE_V8.md](START_HERE_V8.md))

1. **One account runs model 1 (MM) per engine.** Model 1's V7 stack keeps per-symbol process-wide registries
   (`StdvOteRegistry`, `BiasVoteEngine`, `OteAgreementStats`, ...); two instances in one JVM would feed each other's state.
   `MM` on more than one enabled account is refused at the start ("accounts [A, B] are all MM"). A TSS account runs a
   **lean** runner: no V7 stack, no SMT feeds, MNQ candles and the order path only (section 2.3 said "its own strategy
   instance"; it did not say which parts of the runner).
2. **"One `TopstepSession`" is `TopstepConnector.forAccount(id)`.** No new session class: the first connector owns the
   login, the token refresh, the order-flow stream and one market-data poll per symbol; a child connector for each other
   account resolves and guards its own id at `connect()`, polls its own fills and puts its own id on every order. A child
   that subscribes after the owner's backfill gets every candle delivered so far replayed (up to 60,000 a symbol), so the
   second account warms up like the first. The session connector resolves the **first enabled account id** (it needs one
   to resolve); the credentials file's `accountId` is not used once `accounts.keys` is set, but the line must stay (the
   loader requires it).
3. **The entry gate is asked in two places** (3.2): every signal passes `HedgeInterlock.check` in
   `LiveEngineRunner.handleStrategySignal` before the strategy-specific admission (gate name `HEDGE` in the telemetry,
   reason `HEDGE: <interlock reason>`), and TSS asks it once more at its leg decision (`TSS_SKIP_GATE`), so a blocked leg
   is skipped without an entry signal ever being built. The gate runs only for fleet accounts (`accounts.keys` set): the
   single-account engine behaves as before (invariant 4), and without the fleet reconcile its ledger would be stale and
   block everything.
4. **The single-account engine keeps `combined.state`**, as PR 1 deviation 1 said; `combined.A.state` (with the one-time
   rename of `combined.state`) is used when `accounts.keys` is set. The TSS account's phase lives in
   **`tss-phase.<key>.state`** (the fleet core's `PhaseTracker`); `tss.<key>.state` stays the strategy's own day file
   (FLEET_CORE.md listed `tss.<key>.state` for the tracker, TSS.md for the day file; one name cannot hold both).
5. **A fleet TSS account's daily loss limit is the account's MLL** ($2,000, or `tss.maxDailyLoss` when set): section 4
   gives a TSS account the MLL and the `tss.*` limits, and PR 2 deviation 3 refused `tss.mode=LIVE` on model 1's $1,000
   day. The single-account `live.strategy=TSS` still refuses, as PR 2 says.
6. **A strategy change is applied by the fleet runner's 5-second tick** (2.4 "the next decision tick"): the account's
   runner is stopped and a new one started with the new strategy. The files of the strategy about to start are set aside
   as `<file>.<UTC time>.bak` (phase at $0, fresh state file); a phase change keeps the files (the tracker starts the
   phase at $0 itself when the saved phase differs); pause, resume and `enabled=false` keep them too. `enabled=false` on a
   non-flat account flattens first, then disables (dashboard deviation 5 wanted Kill = flatten + disable).
7. **The runner's own fills reach the ledger by a sync of its state**, not per event: after every entry, fill, close and
   candle the account's open position and working entries (its ladder as one `ladder:<symbol>` row) are written to the
   ledger (`position` / `flat` / `workingEntry` / `entryDone`), and the API reconcile replaces them every 30 s.
8. **`GET /api/strategies/today` is served by the fleet engine only** (dashboard deviation 1): 404 without `accounts.keys`
   or before the start, and the dashboard falls back as it already does. Legs come from the per-account runners: TSS shadow
   trades and LIVE trades, `TSS_SKIP_*` rows (`TSS_SKIP_GATE` and `HEDGE` = `BLOCKED`), MM trades and `HEDGE` blocks, and
   the open position as `OPEN`. MM decisions are one `MM_DECISION` telemetry row per half hour, new in this PR
   (`MomentumTrader.Engine.telemetry`, a default no-op for other hosts).
9. **Dashboard contract alignments in Java**: `HedgeStatus.settings.groups` is `string[][]` (`groupsText` keeps the
   `MNQ,NQ;MES,ES` form), `ChangeLogEntry.before/after` are `{field: value}` maps (`field` is still sent),
   `ledgerAgeSeconds` is `null` before the first reconcile and the dashboard shows "never reconciled" (its type is
   `number | null` now).
10. **The watched account (`NONE` or disabled)** has no runner: its balance comes from the session's last
    `/Account/search`, its position from the ledger, and its Flatten answers 409 ("not run by this engine").
11. **The facade's legacy views (Overview, Risk, ...) show the primary runner**: the MM account's when there is one,
    else the first account that trades. The Accounts view is the fleet's.
