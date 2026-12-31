# Fleet core: accounts, hedge interlock, payout tracker

PR 1 of 4 of V8 ([MULTI_ACCOUNT_SPEC.md](MULTI_ACCOUNT_SPEC.md)). It adds the pieces that know about **more than one
account**; it does not yet run two accounts (that is PR 4) and it changes nothing for an existing single-account setup.
`parity/java_signals.csv` is untouched, no strategy decides differently, nothing here connects to or trades an account.

## What it adds

| Piece | Class | What it does |
|---|---|---|
| Account registry | `fleet.AccountRegistry` | reads `accounts.keys` / `accounts.<key>.*`, falls back to today's single account, validates at boot, applies `accounts.json`, logs changes |
| Runtime state | `fleet.AccountRuntimeState` | `~/topstep-trading/accounts.json`: the live assignment and the account-access override |
| Change log | `fleet.AccountChangeLog` | `~/topstep-trading/account_changes.log`, one line per change |
| Account access | `fleet.AccountAccess` | which policy the account guard applies now (spec 2.5) |
| Phase tracker | `risk.PhaseTracker` | the Topstep day and the phase of one account, extracted from `CombinedLimits`; `CombinedLimits` delegates to it |
| Fleet ledger | `fleet.FleetLedger` | what every account under the login holds (positions, working entries), thread-safe |
| Hedge interlock | `fleet.HedgeInterlock` | the entry check, the detected-hedge handling, the events; implements `fleet.EntryGate` |
| Payout tracker | `fleet.PayoutTracker` | both payout paths and the MLL floor, informational |
| Fleet | `fleet.Fleet` | holds all of the above, builds the `AccountView`s, the one object the facade exposes |
| Connector | `TopstepConnector.fetchFleetSnapshots()` etc. | read-only view of every account under the login; `verifyAccounts()` runs the guard on every configured id |
| API | `api-backend` controllers | `/api/accounts`, `/api/hedge/*`, `/api/changes`, `/api/fleet/access`, and the `accounts` / `hedge` WebSocket frames |

## Settings

All in `~/topstep-trading/engine.properties`. Without `accounts.keys` nothing changes: the engine builds one account `A`
from `accountId` (credentials) + `live.strategy` + `account.phase`; `live.strategy=COMBINED` is `MM`.

| Line | Default | Meaning |
|---|---|---|
| `accounts.keys` | unset | the accounts, e.g. `A,B` |
| `accounts.A.id` | | TopstepX account name or numeric id, like `accountId` today (masked in logs and the boot table) |
| `accounts.A.strategy` | `NONE` | `MM` (Model 1, today's COMBINED), `TSS`, `NONE` |
| `accounts.A.phase` | `EVAL` | `EVAL` or `FUNDED`; a change starts the phase at $0 |
| `accounts.A.path` | `STANDARD` | `STANDARD` or `CONSISTENCY`: the payout path (tracker only) |
| `accounts.A.class` | `PRACTICE` | `PRACTICE`, `COMBINE` or `XFA`; the last two need `topstep.allowedAccounts=SIMULATED` |
| `accounts.A.enabled` | `true` | `false` = configured but never logged in to or traded |
| `hedge.groups` | `MNQ,NQ;MES,ES` | opposite sides inside a group across accounts are a hedge |
| `hedge.reconcileSeconds` | `30` | how often every account under the login is read; the ledger is stale after twice that |
| `hedge.autoFlatten` | `true` | a detected hedge flattens the engine-managed position(s) at once |
| `hedge.window.MM` | `10:00-15:30` | New York times in which an MM account may enter (empty = any time) |
| `hedge.window.TSS` | unset | unset = 45 minutes from each `tss.windows` start; London close stays off while any account runs MM |
| `payout.winningDayDollars` | `150` | a day with this much net counts as a winning day (standard path) |
| `payout.requestCap` | `5000` | cap of one payout request |
| `payout.maxLossLimit` | `2000` | the account's MLL, for the floor read-out |

The same keys exist for `B`. A key list with other names (`C`) works; its keys are read but shown as "unknown" in the
boot table.

**The start stops with a clear error** when two accounts have the same id, a value is not one of the allowed ones,
every account is `NONE` or disabled, an enabled account has no id, or an account's class needs `SIMULATED` while the
policy in force is `PRACTICE`. When the connector logs in, every enabled id goes through `TopstepAccountGuard` and the
declared class is compared with the API name (`PRAC` = PRACTICE, `EXPRESS` = XFA, else COMBINE); the first refusal stops
the start.

## Files in `~/topstep-trading`

| File | Holds |
|---|---|
| `accounts.json` | the live assignment of every account (`strategy`, `phase`, `path`, `accountClass`, `enabled`, `paused`) and `access.allowedAccounts`; wins over the properties file |
| `account_changes.log` | `time | who | account | field | before -> after`, appended |
| `combined.<key>.state`, `tss.<key>.state` | the day and phase of one account's strategy (`PhaseTracker.stateFile`). Today's `combined.state` is renamed to `combined.A.state` once by `PhaseTracker.migrateLegacy`; the single-account runner still writes `combined.state` until PR 4 switches it |
| `payout.<key>.state` | the payout tracker's days, payouts and MLL floor |

A broken file is kept as `<file>.bad` and the engine starts without it, as `combined.state` does today.

## Account access: practice, eval, funded (spec 2.5)

`topstep.allowedAccounts=PRACTICE` stays the default and nothing in V8 changes it by itself. The dashboard's
"Account access" switch writes `access.allowedAccounts` to `accounts.json` through `PATCH /api/fleet/access`:

- to `SIMULATED` (Combine and Express Funded become tradeable): the body needs `confirmAccountName`, the exact name of a
  configured account; the change is logged and **takes effect at the next start** (`effectiveAtRestart: true`);
- to `PRACTICE`: no confirmation, **immediate** for every new entry and every new login.

`AccountAccess.effective()` is what `TopstepAccountGuard` applies: the properties file, narrowed by `accounts.json` at
once, widened by it only when the value was there when the engine started. `simulated=false` (real money) is refused
whatever the policy says.

## How the interlock decides

`HedgeInterlock.check(accountKey, root, side)` runs before an entry order, never before an exit. In this order:

1. A hedge was detected and nobody acknowledged it: **block** (every account).
2. The ledger was not reconciled within `2 x hedge.reconcileSeconds` (or never): **block**, `STALE`.
3. The account's strategy is outside its operating window: **block** (`hedge.window.*`).
4. Another account holds a position in the root's group on the opposite side: **block**, "would hedge against B".
5. Another account has a working entry in the group on the opposite side: **block**, "opposing entry working on B".
6. Another account holds the same side: **allowed**, logged `SAME_SIDE`.
7. Otherwise allowed.

"Another account" is every account under the login, also one the engine does not trade (Bryan's hand trade). A block is
not an error: the strategy skips the signal. Every decision but a plain allow is a `HedgeEvent`
(`HEDGE_BLOCK`, `STALE`, `SAME_SIDE`) and a `GateDecisionEvent` with state `FLEET` in the telemetry ring.

**Reconcile.** `Fleet.startReconcile(connector::fetchFleetSnapshots)` reads every account under the login every
`hedge.reconcileSeconds` (`/Account/search`, then `Position/searchOpen` and `Order/searchOpen` per account) and replaces
the ledger. A working order that reduces an open position (its stop or target) is not an entry. Between reconciles the
engine's own fills update the ledger at once (`FleetLedger.position`, `workingEntry`, `entryDone`).

**Detected hedge.** When a reconcile shows opposing positions in one group across two accounts: `HEDGE_DETECTED`
(event, ERROR counter, dashboard banner), the engine-managed position(s) involved are flattened through the
`Flattener` the runner installs (`AUTO_FLATTEN`; off with `hedge.autoFlatten=false`), and every entry is blocked until
`POST /api/hedge/acknowledge` (`ACK`). The same hedge is reported once; after the acknowledge it is a new alert.

**Strategies ask through `EntryGate`:**

```java
public interface EntryGate { boolean allow(String accountKey, String root, Side side); }
// also: default boolean allow(String accountKey, String root, OrderSide entrySide)
```

`Fleet.gate()` returns it. In PR 1 no strategy calls it yet, so the interlock reports `stale` until PR 4 starts the
reconcile; nothing is blocked that was not blocked before.

## Payout tracker

Per account, from TopstepX's own trades once the engine has read them (net, trades made by hand included; MM accounts), else empty:

- standard path: days with net ≥ $150 since the last payout, out of 5;
- consistency path: traded days since the last payout, out of 3, and best day ÷ net ≤ 40%;
- max request = min(50% of the profit above the starting balance, `payout.requestCap`);
- MLL floor: highest end-of-day balance − `payout.maxLossLimit`, locked at the starting balance once it gets there, and
  set to the starting balance after a payout.

`POST /api/accounts/{key}/payout-taken {amount}` is how the engine learns about a payout. It decides nothing.

## API

| Call | Answer |
|---|---|
| `GET /api/accounts` | `AccountView[]` (spec section 6, plus `computedAt`, `gross` (false once matched with TopstepX), `handToday`, `handTradesToday`, `syncedAt`, more payout fields) |
| `GET /api/accounts/{key}` | one `AccountView`; 404 for an unknown key |
| `PATCH /api/accounts/{key}` | `{strategy?, phase?, path?, accountClass?, enabled?, paused?}`; 409 `{reason}` when the account is not flat and `strategy`/`phase` change; 400 for an unknown value |
| `POST /api/accounts/{key}/flatten` | 409 when the account is not running |
| `POST /api/accounts/{key}/payout-taken` | `{amount}` |
| `GET` / `PATCH /api/fleet/access` | `{policy, effectiveAtRestart, accountsAffected, effectiveNow}`; PATCH body `{policy, confirmAccountName}` |
| `GET /api/hedge/status` | `HedgeStatus` plus `settings` |
| `GET /api/hedge/events?limit=` | `{events: HedgeEvent[], count}`, newest first |
| `POST /api/hedge/acknowledge` | the status after the acknowledge |
| `GET /api/changes?limit=` | `{changes: [...], count, file}`, newest first |
| WS `/ws/stream` | after every `account_update` frame: `{"type":"accounts","accounts":[...],"multiAccount","access"}` and `{"type":"hedge","hedge":{...}}` |

Every control (PATCH, flatten, payout-taken, acknowledge, access) answers **403** while `live.enabled=false`, as the
engine controls do today, and **409** when the engine refuses.

## What PR 4 plugs in

Done in PR 4 (`FleetEngineRunner`, see the PR 4 deviations in the spec and [START_HERE_V8.md](START_HERE_V8.md)); the
list stays as the map of the wiring. `EngineFacade.getFleet()` is the entry point. For each account the runner:

1. `fleet.bind(key, AccountFeed)`: balance, P&L, the open position, the `PhaseTracker`, how to flatten;
2. `fleet.setFlattener(...)` once, `fleet.setEventBus(bus)`;
3. `connector.verifyAccounts(...)` through `fleet.registry().verifyWith(...)` after the login;
4. `fleet.startReconcile(connector::fetchFleetSnapshots)`;
5. `fleet.gate().allow(key, "MNQ", side)` before every entry; `fleet.ledger().position(...)` / `workingEntry(...)` /
   `entryDone(...)` from its fills and order events;
6. `PhaseTracker.migrateLegacy(dir.resolve("combined.state"), PhaseTracker.stateFile(dir, "combined", "A"))` once, and
   per-account state files from then on.

Without `accounts.keys` the facade binds the single running account under the registry's first key, and the LIVE
runner's own broker view reaches the ledger (`// V8` in `LiveEngineRunner.brokerView`); the gate is not asked (the
single-account engine behaves as before V8).

## How to test

```bash
./gradlew :trading-engine:test --tests 'com.topstep.trading.fleet.*' --tests 'com.topstep.trading.risk.PhaseTrackerTest' \
    --tests 'com.topstep.trading.risk.CombinedLimitsTest' --tests 'com.topstep.trading.connector.FleetQueriesTest'
./gradlew :api-backend:test --tests 'com.topstep.api.controller.FleetControllersTest'
```

- `HedgeInterlockTest`: invariants 1 and 2 on a scripted ledger (opposite side blocks, same side allowed, stale blocks,
  detected hedge flattens the managed side and pauses, acknowledge resumes, windows).
- `AccountRegistryTest`: the fallback, validation, `accounts.json`, the change log, invariant 3 (not flat → refused),
  invariant 6 (every id verified, one refusal stops), the access switch.
- `FleetQueriesTest`: `fetchFleetSnapshots` against the local fake gateway (every account, entries vs exits), the guard
  on every id, the class check, real money always refused.
- `FleetControllersTest`: the endpoints, the 403 gate, 409 on a non-flat account.
- `PayoutTrackerTest`, `PhaseTrackerTest`: the trackers and the one-time state-file rename.
- `CombinedLimitsTest`, `LiveCombinedTest`, `TopstepEndToEndTest` run unchanged: invariant 4.
