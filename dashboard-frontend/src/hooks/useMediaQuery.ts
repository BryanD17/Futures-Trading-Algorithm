import { useEffect, useState } from 'react'

/**
 * Subscribe to a CSS media query. Used for the phone layout switch
 * (`(max-width: 760px)`) where the DOM has to change, not just the CSS:
 * the dialogs become bottom sheets and the header reorders its controls.
 */
export function useMediaQuery(query: string): boolean {
  const get = () => (typeof window !== 'undefined' && window.matchMedia ? window.matchMedia(query).matches : false)
  const [matches, setMatches] = useState<boolean>(get)

  useEffect(() => {
    if (typeof window === 'undefined' || !window.matchMedia) return
    const mql = window.matchMedia(query)
    const onChange = (e: MediaQueryListEvent) => setMatches(e.matches)
    setMatches(mql.matches)
    if (typeof mql.addEventListener === 'function') {
      mql.addEventListener('change', onChange)
      return () => mql.removeEventListener('change', onChange)
    }
    mql.addListener(onChange)
    return () => mql.removeListener(onChange)
  }, [query])

  return matches
}

export const PHONE_QUERY = '(max-width: 760px)'
