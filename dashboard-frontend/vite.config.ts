/// <reference types="vitest" />
import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { fleetMockPlugin } from './mock/fleetServer'

// https://vitejs.dev/config/
// The API target is overridable so the dashboard can be pointed at a
// throwaway backend on a spare port (V4 Agent 06 used this to gather Bot
// Chart evidence without disturbing an engine already bound to 8080).
// Unset — the normal case — it is the local backend on 8080 (it listens on 127.0.0.1 only).
const API_TARGET = process.env.VITE_API_TARGET || 'http://127.0.0.1:8080'

export default defineConfig(({ mode }) => {
  // `npm run dev:mock` = `vite --mode mock`: the V8 fleet API and /ws/stream
  // are served in-process by mock/fleetServer.ts and nothing is proxied, so
  // the dashboard runs with no Java backend at all.
  const mock = mode === 'mock'
  return {
    plugins: mock ? [react(), fleetMockPlugin()] : [react()],
    server: {
      port: 3000,
      proxy: mock
        ? undefined
        : {
            '/api': {
              target: API_TARGET,
              changeOrigin: true,
            },
            '/ws': {
              target: API_TARGET,
              changeOrigin: true,
              ws: true,
            },
          },
    },
    test: {
      environment: 'jsdom',
      globals: false,
      setupFiles: ['./vitest.setup.ts'],
      include: ['src/**/*.test.{ts,tsx}', 'mock/**/*.test.ts'],
      css: false,
    },
  }
})
