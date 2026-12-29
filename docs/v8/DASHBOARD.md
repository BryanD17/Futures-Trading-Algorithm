# V8 dashboard: the Accounts (fleet) view

PR 3 of 4 (`feat/v8-03-dashboard`). Implements spec section 7 against the API contract in section 6 of `MULTI_ACCOUNT_SPEC.md`. Everything lives under `dashboard-frontend/src/components/fleet/`, `src/services/fleetApi.ts`, `src/types/fleet.ts` and `dashboard-frontend/mock/`.

## Running it

| Command | What it does |
|---|---|
| `npm run dev` | Dashboard on http://localhost:3000 proxied to the Java backend on 127.0.0.1:8080 (unchanged). |
| `npm run dev:mock` | Dashboard on http://localhost:3000 against the **in-process mock backend**; no Java needed. |
| `npm run test` | vitest + Testing Library (jsdom). |
| `npm run lint` | eslint, `--max-warnings 0`. |
| `npm run build` | `tsc` + Vite production build. |
| `npm run typecheck` | Type-checks `src/` and the mock/Vite config project. |

### The mock backend

`mock/fleetState.ts` is a pure state machine (also used by the tests); `mock/fleetServer.ts` wires it into Vite as middleware for `/api/*` and serves `/ws/stream` (a frame per second with `accounts` and `hedge` payloads). It answers the way `api-backend` will:

- `PATCH /api/accounts/{key}` with `strategy` or `phase` on an account that holds a position or working order → **409** `{reason}`. Path, class, enabled and paused never need a flat account.
- `POST /api/accounts/{key}/flatten` closes the position (books open P&L) and cancels orders.
- `POST /api/accounts/{key}/payout-taken` `{amount}` → tracker reset, `mllFloor` 0; non-positive amount → 400.
- `POST /api/hedge/acknowledge` clears `detected` / `pausedForHedge`, appends an `ACK` event, un-pauses the accounts.
- `PATCH /api/fleet/access` `{policy:'SIMULATED', confirmAccountName}` → 400 when the name matches no affected account; `{policy:'PRACTICE'}` is accepted as-is. `effectiveAtRestart` is true when the engine was running at the time.
- Every control answers **403** when the mock is built with `liveEnabled:false` (mirrors `live.enabled=false`).
- Unknown `/api/*` paths answer 404 JSON (never Vite's SPA fallback).

Scenarios, chosen with a query on the page URL (a document load with `?scenario=` always starts that scenario fresh):

| URL | State |
|---|---|
| `http://localhost:3000/?scenario=normal` | A: MM LIVE, long 5 MNQ, one working order; B: TSS SHADOW, flat. One HEDGE_BLOCK today → amber light. |
| `http://localhost:3000/?scenario=hedge-detected` | A manual SHORT on an unmanaged account (`PRAC-V2-50K-C`) against A's long: A auto-flattened, every account paused, red light and banner until Acknowledge. |
| `http://localhost:3000/?scenario=stale` | Ledger age 185 s and growing: amber light, "ledger stale" notice, STALE event. |

`GET /__mock/strategies?serve=false` makes `GET /api/strategies/today` return 404 so the strategy tiles' fallback can be seen.

The legacy tabs (Overview, Risk, ...) are not served by the mock; they show their own "not reachable" states.

## Landing view

`App.tsx` calls `GET /api/accounts` once at mount. More than one account → the **Accounts** tab is the landing view. One account, an error or a pre-V8 backend → **Overview** stays the landing view and Accounts is a tab. The main area renders nothing until that decision is made (bounded to 2.5 s) so the single-account widgets never mount for a fleet.

## Panels

### Fleet header (`FleetHeader.tsx`)

| Element | Source |
|---|---|
| Engine state chip (RUNNING / PAUSED / STOPPED · mode), "controls read-only" when `liveEnabled=false` | `GET /api/status` |
| Hedge interlock light: **green** = reconciled < 60 s and no block in the last hour; **amber** = blocks today, a block in the last hour, or a stale ledger; **red** = `detected` or `pausedForHedge` | `GET /api/hedge/status`, `GET /api/hedge/events` (rule in `fleetLogic.interlockLight`) |
| ET and CT clocks, "LIVE NOW · MM Regular session until 15:30 ET" or "No window live · next TSS ASIA_OPEN at 20:00 ET" | local clock + windows from `GET /api/strategies/today`, spec 3.4 defaults otherwise |
| **Account access** button (Practice only / Practice + eval/funded; dot when `effectiveAtRestart`) | `GET /api/fleet/access`; opens the dialog below |
| **Pause all** / **Resume all** (two-step) | `PATCH /api/accounts/{key}` `{paused}` for every enabled account |
| **Kill switch** (two-step) | `POST /api/control/killswitch?reason=` (existing endpoint: flatten everything, stop) |

### Account access dialog (`AccountAccessDialog.tsx`, spec 2.5)

Widening to Practice + eval/funded is three steps: (1) the accounts whose class is COMBINE/XFA and become tradeable; (2) type one of their names or ids (Next stays disabled until it matches; the backend re-checks and answers 400); (3) confirm → `PATCH /api/fleet/access {policy:'SIMULATED', confirmAccountName}`. The result screen says "takes effect at the next engine start" and offers **Stop engine now** (two-step → `POST /api/control/stop`). Switching back is one click → `PATCH /api/fleet/access {policy:'PRACTICE'}` and applies to new entries immediately.

### Account cards (`AccountCard.tsx`, spec 7.2)

Strategy badge MM / TSS / NONE, LIVE / SHADOW tag, phase, path and class chips, status chip; balance; phase profit with progress bar to $3,000; MLL floor and room; today's P&L (booked + open) with room to the day's loss and win limits; working orders; open position row (side, qty, entry, open P&L, since); last decision line. Footer: "Gross of commissions · as of HH:MM:SS CT".

| Control | Endpoint |
|---|---|
| Assign… | opens the Assign strategy dialog |
| Pause / Resume (two-step) | `PATCH /api/accounts/{key}` `{paused}` |
| Flatten (two-step, disabled when flat) | `POST /api/accounts/{key}/flatten` |
| Kill (two-step) | `POST /api/accounts/{key}/flatten` then `PATCH /api/accounts/{key}` `{enabled:false, paused:true}` |

### Assign strategy dialog (`AssignStrategyDialog.tsx`, spec 7.3)

Strategy radios with one-line descriptions; Mode (read-only: `tss.mode` is a config key, not in the PATCH body); Phase, Payout path, Account class selects; Enabled switch. A flat-state banner says whether strategy/phase can change now. The interlock-consequences panel is computed from the other accounts ("Both accounts will trade MNQ…", "TSS London-close window stays off…", "Switching strategy resets phase profit to $0…"). **Review changes** shows a before/after table; **Confirm** sends `PATCH /api/accounts/{key}` with only the changed fields. A 409 shows the engine's `reason` and offers **Flatten, then switch** (itself two-step), which calls `POST …/flatten` and then retries the PATCH.

### Hedge interlock panel (`HedgeInterlockPanel.tsx`, spec 7.4)

Ledger table of every account under the login: the managed accounts from `GET /api/accounts` (flat or not) plus any unmanaged id in `HedgeStatus.positions` (amber "no" in the Managed column). Events timeline, newest first, colour-coded by kind. Settings read-out (groups, reconcile seconds, auto-flatten) from `HedgeStatus.settings`, or the spec defaults marked "engine did not report". When `detected` / `pausedForHedge`: red banner at the top of the page, red panel, **Acknowledge** (two-step) → `POST /api/hedge/acknowledge`, and the banner clears from the returned status. Stale ledger: amber notice ("entries blocked, exits never").

### Payout tracker (`PayoutTracker.tsx`, spec 7.5)

Per account. Standard path: winning days (net ≥ $150) / 5 and net since last payout. Consistency path: traded days / 3 and best day ÷ net profit ≤ 40%. Best day, net since reset, max request (min(50% balance, cap)), MLL floor, winning and traded days. **Mark payout taken…** reveals an amount field; **Mark taken** is two-step → `POST /api/accounts/{key}/payout-taken {amount}`. Above the tracker's max request only warns (the engine cannot see payouts; the operator's number wins). Footer notes gross of commissions and the 17:00 / 16:00 CT day rules.

### Strategy tiles (`StrategyTile.tsx`, spec 7.6)

MM today and TSS today: operating windows with the live one lit (disabled windows struck through), decisions, trades/legs table (time, account, window, side, qty, entry, exit, P&L, outcome; **blocked legs in amber**), and for TSS the shadow results (legs closed, target/stop, simulated net). Source: `GET /api/strategies/today`. When the backend answers 404 the tile says so and falls back to each account's `lastDecision` and the HEDGE_BLOCK events.

### Change log (`ChangeLog.tsx`, spec 7.7)

`GET /api/changes?limit=50`: when, who, account (or `fleet` for the access policy), field-by-field before → after.

## Live data flow

`useFleet()` polls every endpoint every 5 s (`Promise.allSettled`, so a missing feed never blanks the cards) and subscribes to `/ws/stream`; `websocket.ts` now extracts `accounts` and `hedge` from any frame, either inline on the existing `account_update` frame or as `{type:'accounts'}` / `{type:'hedge'}` frames, without changing what the legacy listeners receive. Control calls apply the returned `AccountView` / `HedgeStatus` immediately and trigger a refresh.

## Errors and 403

`fleetApi.ts` turns every failure into `FleetApiError {status, reason, body}`; `reason` comes from the backend's `reason`, `message` or `error` field. Status 409 is shown with the reason (and the flatten offer in the assign dialog); 400 is shown inline; 404 on an optional feed enables the fallback.

**All controls return 403 when `live.enabled=false`** (existing `ControlController` behaviour, kept for the fleet endpoints). The view detects `liveEnabled=false` from `GET /api/status`, shows a read-only notice and disables the controls with a tooltip that says why; a 403 that still arrives is shown as "Topstep LIVE is off (live.enabled=false); controls are read-only".

## Design

Tokens are CSS custom properties on `.fleet` (`fleet.css`): background `#0e1417`, cards `#131b1f` with `#1f2b30` borders and 14 px radius, text `#d7e1e3`, muted `#8fa3a8`, MM `#5fd3b3`/`#7fcbb6`, TSS `#e8b86d`, positive `#7fcbb6` on `#122a24`, negative `#e89a85`, hedge surface `#3a1f1c` with `#f0a898`. IBM Plex Sans for text, IBM Plex Mono with tabular numerals for every number (Google Fonts link in `index.html`, system fallbacks offline). 44 px minimum touch targets, visible focus rings, AA contrast on every pair. Dialogs trap focus, close on Escape and restore focus. Every destructive or account-changing control is a `TwoStepButton` (click arms, click again confirms, Cancel/Escape/8 s disarm). Under 760 px every grid stacks to one column, header controls go full width and dialogs become bottom sheets; the legacy tab strip scrolls instead of widening the page.

## Tests

`npm run test` covers: the interlock light rule; operating windows; payout checklist for both paths; the 409 path in the assign dialog (reason shown, flatten-then-switch calls flatten before the retry); two-step controls cannot fire on one click and their arm expires; Acknowledge calls the endpoint and clears the banner; the three-step access flow including the 400 return to step 2; the phone layout at 390 px; mock state transitions; WS frame extraction.
