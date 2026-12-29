/**
 * Vite dev middleware that serves the V8 fleet API and the /ws/stream tick
 * from `FleetMockState`, so the dashboard can be built and demoed without
 * the Java backend. Enabled by `npm run dev:mock` (vite --mode mock).
 *
 *   http://localhost:3000/?scenario=normal | hedge-detected | stale
 *
 * The scenario query on the document request resets the state; it is also
 * accepted on any /api request and on GET /__mock/scenario?scenario=...
 */
import type { IncomingMessage, ServerResponse } from 'node:http'
import type { Duplex } from 'node:stream'
import type { Plugin, ViteDevServer } from 'vite'
import { WebSocketServer, type WebSocket } from 'ws'
import { FleetMockState, SCENARIOS, type MockOptions, type Scenario } from './fleetState'

export interface FleetMockPluginOptions extends MockOptions {
  scenario?: Scenario
  /** Tick period for the WS frame; the real handler broadcasts every second. */
  tickMs?: number
}

function readBody(req: IncomingMessage): Promise<unknown> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = []
    req.on('data', (c: Buffer) => chunks.push(c))
    req.on('end', () => {
      const text = Buffer.concat(chunks).toString('utf8')
      if (!text) return resolve(undefined)
      try {
        resolve(JSON.parse(text))
      } catch {
        resolve(undefined)
      }
    })
    req.on('error', reject)
  })
}

function sendJson(res: ServerResponse, status: number, body: unknown): void {
  res.statusCode = status
  res.setHeader('Content-Type', 'application/json; charset=utf-8')
  res.setHeader('Cache-Control', 'no-store')
  res.end(JSON.stringify(body ?? null))
}

function asScenario(v: string | null): Scenario | null {
  return v && (SCENARIOS as string[]).includes(v) ? (v as Scenario) : null
}

export function fleetMockPlugin(opts: FleetMockPluginOptions = {}): Plugin {
  const state = new FleetMockState(opts.scenario ?? 'normal', opts)
  const tickMs = opts.tickMs ?? 1000

  return {
    name: 'v8-fleet-mock',
    apply: 'serve',
    configureServer(server: ViteDevServer) {
      // --- REST -------------------------------------------------------------
      server.middlewares.use((req, res, next) => {
        void (async () => {
          const url = new URL(req.url ?? '/', 'http://localhost')
          const requested = asScenario(url.searchParams.get('scenario'))

          if (url.pathname === '/__mock/scenario') {
            if (requested) state.reset(requested)
            return sendJson(res, 200, { scenario: state.scenario, scenarios: SCENARIOS })
          }
          if (url.pathname === '/__mock/strategies') {
            // ?serve=false makes GET /api/strategies/today 404 to exercise the fallback.
            state.serveStrategies = url.searchParams.get('serve') !== 'false'
            return sendJson(res, 200, { serveStrategies: state.serveStrategies })
          }
          const isApi = url.pathname.startsWith('/api/')
          // A document load with ?scenario= always starts that scenario fresh
          // (reload = reset); on /api requests it only switches when different.
          if (requested && (!isApi || requested !== state.scenario)) {
            state.reset(requested)
            server.config.logger.info(`[fleet-mock] scenario -> ${requested}`)
          }
          if (!isApi) return next()

          state.tick()
          const body = req.method === 'GET' ? undefined : await readBody(req)
          const out = state.handle(req.method ?? 'GET', url.pathname, url.searchParams, body)
          // Never let an unknown /api path fall through to Vite's SPA fallback:
          // the legacy panels would receive index.html with a 200 and crash.
          sendJson(res, out?.status ?? 404, out?.body ?? { reason: `Not served by the fleet mock: ${url.pathname}` })
        })().catch(next)
      })

      // --- WS /ws/stream ------------------------------------------------------
      const wss = new WebSocketServer({ noServer: true })
      const clients = new Set<WebSocket>()
      wss.on('connection', (socket) => {
        clients.add(socket)
        socket.on('close', () => clients.delete(socket))
        socket.on('message', (data) => {
          if (data.toString() === 'ping') socket.send('pong')
        })
        socket.send(JSON.stringify(state.frame()))
      })
      const timer = setInterval(() => {
        if (clients.size === 0) return
        state.tick()
        const frame = JSON.stringify(state.frame())
        for (const c of clients) if (c.readyState === c.OPEN) c.send(frame)
      }, tickMs)

      const onUpgrade = (req: IncomingMessage, socket: Duplex, head: Buffer) => {
        const url = new URL(req.url ?? '/', 'http://localhost')
        if (url.pathname !== '/ws/stream') return // Vite HMR handles its own upgrade
        wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req))
      }
      server.httpServer?.on('upgrade', onUpgrade)
      server.httpServer?.on('close', () => {
        clearInterval(timer)
        for (const c of clients) c.terminate()
        wss.close()
      })

      server.config.logger.info(
        `[fleet-mock] serving /api/accounts, /api/hedge/*, /api/fleet/access, /api/changes, /ws/stream ` +
          `(scenario=${state.scenario}; switch with ?scenario=${SCENARIOS.join('|')})`,
      )
    },
  }
}
