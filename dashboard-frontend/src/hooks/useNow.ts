import { useEffect, useState } from 'react'

/** Wall clock in ms, re-rendering every `periodMs` (default 1 s). */
export function useNow(periodMs = 1000): number {
  const [now, setNow] = useState(() => Date.now())
  useEffect(() => {
    const id = window.setInterval(() => setNow(Date.now()), periodMs)
    return () => window.clearInterval(id)
  }, [periodMs])
  return now
}
