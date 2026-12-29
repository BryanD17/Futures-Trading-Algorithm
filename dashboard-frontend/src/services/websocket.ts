import type { AccountView, HedgeStatus } from '../types/fleet';

export interface AccountUpdate {
  type: string;
  timestamp: number;
  balance: number;
  equity: number;
  realizedPnL: number;
  unrealizedPnL: number;
  dailyPnL: number;
  openPositions: number;
  mode: string;
  running: boolean;
  paused: boolean;
  inGoodStanding: boolean;
  remainingDailyLoss: number;
  remainingDrawdown: number;
}

type UpdateCallback = (update: AccountUpdate) => void;

/**
 * V8: the stream gains `accounts` and `hedge` frames every tick (spec 6).
 * Two wire shapes are accepted so neither side has to wait for the other:
 *   - typed frames   {type:'accounts', accounts: AccountView[]}  /  {type:'hedge', hedge: HedgeStatus}
 *   - inline fields  {type:'account_update', ..., accounts: [...], hedge: {...}}
 * Anything else on the socket still reaches the legacy AccountUpdate callbacks.
 */
export interface FleetFrame {
  accounts?: AccountView[];
  hedge?: HedgeStatus;
  timestamp?: number;
}

type FleetCallback = (frame: FleetFrame) => void;

/** Pure: pull fleet payloads out of any decoded frame (null when none). */
export function extractFleetFrame(raw: unknown): FleetFrame | null {
  if (!raw || typeof raw !== 'object') return null;
  const msg = raw as Record<string, unknown>;
  const frame: FleetFrame = {};
  if (Array.isArray(msg.accounts)) frame.accounts = msg.accounts as AccountView[];
  if (msg.hedge && typeof msg.hedge === 'object') frame.hedge = msg.hedge as HedgeStatus;
  if (msg.type === 'hedge' && msg.status && typeof msg.status === 'object') {
    frame.hedge = msg.status as HedgeStatus;
  }
  if (typeof msg.timestamp === 'number') frame.timestamp = msg.timestamp;
  return frame.accounts || frame.hedge ? frame : null;
}

class TradingWebSocket {
  private ws: WebSocket | null = null;
  private callbacks: Set<UpdateCallback> = new Set();
  private fleetCallbacks: Set<FleetCallback> = new Set();
  private reconnectTimeout: number | null = null;
  private reconnectAttempts = 0;

  constructor() {
    // Kick a reconnect when the tab becomes visible or the network returns —
    // otherwise a backend restart while the tab is backgrounded leaves the
    // dashboard silently stale.
    if (typeof document !== 'undefined') {
      document.addEventListener('visibilitychange', () => {
        if (document.visibilityState === 'visible' && this.hasSubscribers()) {
          this.reconnectAttempts = 0;
          this.connect();
        }
      });
    }
    if (typeof window !== 'undefined') {
      window.addEventListener('online', () => {
        if (this.hasSubscribers()) {
          this.reconnectAttempts = 0;
          this.connect();
        }
      });
    }
  }

  connect() {
    if (this.ws?.readyState === WebSocket.OPEN) {
      return;
    }

    const protocol = window.location.protocol === 'https:' ? 'wss:' : 'ws:';
    const wsUrl = `${protocol}//${window.location.host}/ws/stream`;

    try {
      this.ws = new WebSocket(wsUrl);

      this.ws.onopen = () => {
        console.log('WebSocket connected');
        this.reconnectAttempts = 0;
      };

      this.ws.onmessage = (event) => {
        try {
          const decoded = JSON.parse(event.data);
          const fleet = extractFleetFrame(decoded);
          if (fleet) {
            this.fleetCallbacks.forEach(cb => cb(fleet));
          }
          // A pure fleet frame carries no balance fields; keep it away from
          // the legacy listeners so they never see undefined numbers.
          if (decoded?.type !== 'accounts' && decoded?.type !== 'hedge') {
            const update: AccountUpdate = decoded;
            this.callbacks.forEach(cb => cb(update));
          }
        } catch (e) {
          console.error('Failed to parse WebSocket message:', e);
        }
      };

      this.ws.onclose = () => {
        console.log('WebSocket disconnected');
        this.scheduleReconnect();
      };

      this.ws.onerror = (error) => {
        console.error('WebSocket error:', error);
      };

    } catch (e) {
      console.error('Failed to create WebSocket:', e);
      this.scheduleReconnect();
    }
  }

  private scheduleReconnect() {
    // Never give up: exponential backoff capped at 30s. A hard cap on
    // attempts left the dashboard permanently stale after ~10 failures
    // (backend restart, laptop sleep) with no way back except a reload.
    if (this.reconnectTimeout) {
      clearTimeout(this.reconnectTimeout);
    }

    const delay = Math.min(1000 * Math.pow(2, Math.min(this.reconnectAttempts, 5)), 30000);
    this.reconnectAttempts++;

    this.reconnectTimeout = window.setTimeout(() => {
      console.log(`Reconnecting... (attempt ${this.reconnectAttempts})`);
      this.connect();
    }, delay);
  }

  private hasSubscribers(): boolean {
    return this.callbacks.size > 0 || this.fleetCallbacks.size > 0;
  }

  subscribe(callback: UpdateCallback) {
    this.callbacks.add(callback);
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      this.connect();
    }
    return () => this.callbacks.delete(callback);
  }

  /** V8: accounts / hedge frames only. Same reconnect behaviour as subscribe(). */
  subscribeFleet(callback: FleetCallback) {
    this.fleetCallbacks.add(callback);
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      this.connect();
    }
    return () => this.fleetCallbacks.delete(callback);
  }

  disconnect() {
    if (this.reconnectTimeout) {
      clearTimeout(this.reconnectTimeout);
    }
    if (this.ws) {
      this.ws.close();
      this.ws = null;
    }
  }
}

export const tradingWebSocket = new TradingWebSocket();
