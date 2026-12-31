/**
 * V8 fleet contract — mirrors docs/v8/MULTI_ACCOUNT_SPEC.md section 6 field
 * for field. The Java side (api-backend) serialises exactly these shapes; do
 * not rename a field here without changing the spec and the controller.
 */

export type StrategyKind = 'MM' | 'TSS' | 'NONE';

export type AccountMode = 'LIVE' | 'SHADOW';
export type AccountPhase = 'EVAL' | 'FUNDED';
export type PayoutPath = 'STANDARD' | 'CONSISTENCY';
/** Spec 2.5: PRACTICE trades under the default guard; COMBINE / XFA need SIMULATED. */
export type AccountClass = 'PRACTICE' | 'COMBINE' | 'XFA';
export type PositionSide = 'LONG' | 'SHORT';

export type AccountStatus =
  | 'TRADING'
  | 'FLAT'
  | 'DAY_ENDED_WIN'
  | 'DAY_ENDED_LOSS'
  | 'PHASE_DONE'
  | 'BLOWN'
  | 'PAUSED'
  | 'DISABLED';

export interface AccountPosition {
  symbol: string;
  side: PositionSide;
  qty: number;
  avgPrice: number;
  /** ISO-8601 time the position was opened. */
  since: string;
}

export interface PayoutState {
  winningDays: number;
  tradedDays: number;
  bestDay: number;
  netSinceReset: number;
  /** bestDay / netSinceReset as a percentage; null when netSinceReset <= 0. */
  consistencyPct: number | null;
  eligible: boolean;
  maxRequest: number;
}

export interface AccountView {
  key: string;
  id: string;
  displayName: string;
  strategy: StrategyKind;
  mode: AccountMode;
  phase: AccountPhase;
  path: PayoutPath;
  accountClass: AccountClass;
  enabled: boolean;
  paused: boolean;
  balance: number;
  phaseProfit: number;
  todayPnl: number;
  openPnl: number;
  mllFloor: number;
  roomToMll: number;
  dayLossRoom: number | null;
  dayWinRoom: number | null;
  position: AccountPosition | null;
  workingOrders: number;
  status: AccountStatus;
  payout: PayoutState;
  lastDecision: { at: string; text: string } | null;
  /** Net $ of today's trades made by hand; null or missing until the engine has read TopstepX's trades. */
  handToday?: number | null;
  handTradesToday?: number;
  /** When the engine last took over TopstepX's own numbers (net of fees); null or missing before that. */
  syncedAt?: string | null;
}

export type HedgeEventKind =
  | 'HEDGE_BLOCK'
  | 'HEDGE_DETECTED'
  | 'SAME_SIDE'
  | 'STALE'
  | 'AUTO_FLATTEN'
  | 'ACK';

export interface HedgeEvent {
  at: string;
  kind: HedgeEventKind;
  account: string;
  otherAccount: string | null;
  root: string;
  side: string;
  text: string;
}

export interface HedgeLedgerPosition {
  accountId: string;
  /** false for an account under the login the engine does not trade. */
  managed: boolean;
  root: string;
  side: PositionSide;
  qty: number;
}

export interface HedgeStatus {
  /** Seconds since the last fleet-wide reconcile; null before the first one (the engine sends null, never a made-up number). */
  ledgerAgeSeconds: number | null;
  stale: boolean;
  detected: boolean;
  pausedForHedge: boolean;
  positions: HedgeLedgerPosition[];
  blocksToday: number;
  lastEvent: HedgeEvent | null;
  /**
   * Not in spec section 6 (see "Deviations"): the panel's settings read-out
   * (groups, reconcile seconds, auto-flatten). Optional; the dashboard shows
   * the spec defaults marked "engine did not report" when it is absent.
   */
  settings?: HedgeSettings;
}

export interface HedgeSettings {
  /** Correlation groups, e.g. [["MNQ","NQ"],["MES","ES"]]. */
  groups: string[][];
  reconcileSeconds: number;
  autoFlatten: boolean;
}

/** Flat field map in a change-log line: assignment fields, `policy`, `payout`, ... */
export type ChangeFields = Record<string, string | number | boolean | null>;

/** One line of ~/topstep-trading/account_changes.log (GET /api/changes). */
export interface ChangeLogEntry {
  at: string;
  who: string;
  /** Account key, or "fleet" for engine-wide changes such as the access policy. */
  account: string;
  before: ChangeFields;
  after: ChangeFields;
}

/** The mutable part of an account: the PATCH /api/accounts/{key} body. */
export interface AccountAssignment {
  strategy: StrategyKind;
  phase: AccountPhase;
  path: PayoutPath;
  accountClass: AccountClass;
  enabled: boolean;
  paused: boolean;
}

export type AccountPatch = Partial<AccountAssignment>;

/** Spec 2.5: which account classes the engine's guard lets through. */
export type AccessPolicy = 'PRACTICE' | 'SIMULATED';

/** GET/PATCH /api/fleet/access. */
export interface FleetAccess {
  policy: AccessPolicy;
  /** true when a widened policy is written but the running engine still enforces the old one. */
  effectiveAtRestart: boolean;
  /** Account keys whose class needs SIMULATED (become tradeable when widened). */
  accountsAffected: string[];
}

export interface FleetAccessPatch {
  policy: AccessPolicy;
  /** Required when widening to SIMULATED: the operator types an affected account's name. 400 on mismatch. */
  confirmAccountName?: string;
}

/**
 * Not in spec section 6 (see "Deviations"): the strategy tiles need today's
 * decisions and legs per strategy, which no listed endpoint carries. The
 * dashboard reads GET /api/strategies/today and degrades to the account
 * cards' lastDecision plus hedge events when the endpoint is absent (404).
 */
export interface StrategyLeg {
  at: string;
  account: string;
  /** TSS window name or MM half-hour label. */
  window: string;
  side: PositionSide | null;
  qty: number;
  entry: number | null;
  exit: number | null;
  /** Realised or simulated P&L in dollars, gross of commissions. */
  pnl: number | null;
  outcome: 'TARGET' | 'STOP' | 'OPEN' | 'SKIPPED' | 'BLOCKED' | 'TIMEOUT';
  shadow: boolean;
  note: string;
}

export interface StrategyDay {
  strategy: Exclude<StrategyKind, 'NONE'>;
  /** Accounts currently assigned to this strategy. */
  accounts: string[];
  /** Operating windows in ET as "HH:MM-HH:MM" with a label. */
  windows: { label: string; startEt: string; endEt: string; enabled: boolean }[];
  decisions: { at: string; account: string; text: string }[];
  legs: StrategyLeg[];
  /** Computed at (ISO). Every number on the tile shows this time. */
  asOf: string;
}
