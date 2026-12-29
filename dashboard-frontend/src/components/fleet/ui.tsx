import { useCallback, useEffect, useId, useRef, useState } from 'react'
import type { ReactNode, KeyboardEvent as ReactKeyboardEvent } from 'react'

/* ----------------------------------------------------------------------------
 * Small presentational primitives shared by the fleet panels. Styling lives in
 * fleet.css under the .fleet scope; these components only own behaviour.
 * ------------------------------------------------------------------------- */

export type Tone = 'neutral' | 'mm' | 'tss' | 'pos' | 'neg' | 'warn' | 'info'

export function Chip({ tone = 'neutral', children, title }: { tone?: Tone; children: ReactNode; title?: string }) {
  return (
    <span className={`fl-chip fl-chip--${tone}`} title={title}>
      {children}
    </span>
  )
}

export function Mono({ children, className = '', title }: { children: ReactNode; className?: string; title?: string }) {
  return (
    <span className={`fl-mono ${className}`.trim()} title={title}>
      {children}
    </span>
  )
}

export function Panel({
  title,
  subtitle,
  actions,
  footer,
  tone,
  children,
  as = 'section',
  className = '',
  labelledBy,
}: {
  title: ReactNode
  subtitle?: ReactNode
  actions?: ReactNode
  footer?: ReactNode
  tone?: 'danger' | 'warn'
  children: ReactNode
  as?: 'section' | 'article'
  className?: string
  labelledBy?: string
}) {
  const id = useId()
  const headingId = labelledBy ?? `fl-panel-${id}`
  const Tag = as
  return (
    <Tag className={`fl-panel ${tone ? `fl-panel--${tone}` : ''} ${className}`.trim()} aria-labelledby={headingId}>
      <header className="fl-panel__head">
        <div className="fl-panel__titles">
          <h3 id={headingId} className="fl-panel__title">
            {title}
          </h3>
          {subtitle && <p className="fl-panel__subtitle">{subtitle}</p>}
        </div>
        {actions && <div className="fl-panel__actions">{actions}</div>}
      </header>
      <div className="fl-panel__body">{children}</div>
      {footer && <footer className="fl-panel__foot">{footer}</footer>}
    </Tag>
  )
}

export function Meter({
  value,
  tone = 'mm',
  label,
}: {
  /** 0..1 */
  value: number
  tone?: 'mm' | 'tss' | 'pos' | 'neg' | 'warn'
  label: string
}) {
  const pct = Math.round(Math.min(1, Math.max(0, value)) * 100)
  return (
    <div className={`fl-meter fl-meter--${tone}`} role="progressbar" aria-label={label} aria-valuemin={0} aria-valuemax={100} aria-valuenow={pct}>
      <div className="fl-meter__fill" style={{ width: `${pct}%` }} />
    </div>
  )
}

export function KeyValue({ label, children, hint }: { label: ReactNode; children: ReactNode; hint?: string }) {
  return (
    <div className="fl-kv" title={hint}>
      <dt className="fl-kv__label">{label}</dt>
      <dd className="fl-kv__value">{children}</dd>
    </div>
  )
}

export function Notice({ tone, children, role }: { tone: 'danger' | 'warn' | 'ok' | 'info'; children: ReactNode; role?: 'alert' | 'status' }) {
  return (
    <div className={`fl-notice fl-notice--${tone}`} role={role ?? (tone === 'danger' ? 'alert' : 'status')}>
      {children}
    </div>
  )
}

/* ----------------------------------------------------------------------------
 * TwoStepButton: a destructive / account-changing control can never fire on
 * one click. First click arms it (label becomes the confirm text, a Cancel
 * appears, the arm expires after `armMs`), second click on the same control
 * runs the action. Escape or Cancel disarms. The armed state is announced.
 * ------------------------------------------------------------------------- */

export interface TwoStepButtonProps {
  label: ReactNode
  confirmLabel?: ReactNode
  onConfirm: () => void | Promise<void>
  variant?: 'default' | 'primary' | 'danger' | 'warn' | 'ghost'
  disabled?: boolean
  disabledReason?: string
  busy?: boolean
  /** How long the armed state lasts before it resets (ms). */
  armMs?: number
  size?: 'md' | 'sm'
  className?: string
  'aria-label'?: string
}

export function TwoStepButton({
  label,
  confirmLabel,
  onConfirm,
  variant = 'default',
  disabled = false,
  disabledReason,
  busy = false,
  armMs = 8000,
  size = 'md',
  className = '',
  'aria-label': ariaLabel,
}: TwoStepButtonProps) {
  const [armed, setArmed] = useState(false)
  const [running, setRunning] = useState(false)
  const timer = useRef<number | null>(null)
  const btnRef = useRef<HTMLButtonElement>(null)

  const disarm = useCallback(() => {
    setArmed(false)
    if (timer.current) {
      window.clearTimeout(timer.current)
      timer.current = null
    }
  }, [])

  useEffect(() => () => disarm(), [disarm])

  const onClick = async () => {
    if (disabled || busy || running) return
    if (!armed) {
      setArmed(true)
      timer.current = window.setTimeout(() => setArmed(false), armMs)
      return
    }
    disarm()
    setRunning(true)
    try {
      await onConfirm()
    } finally {
      setRunning(false)
    }
  }

  const onKeyDown = (e: ReactKeyboardEvent<HTMLButtonElement>) => {
    if (e.key === 'Escape' && armed) {
      e.stopPropagation()
      disarm()
    }
  }

  const isBusy = busy || running
  return (
    <span className={`fl-twostep ${armed ? 'is-armed' : ''}`.trim()}>
      <button
        ref={btnRef}
        type="button"
        className={`fl-btn fl-btn--${variant} fl-btn--${size} ${armed ? 'fl-btn--armed' : ''} ${className}`.trim()}
        onClick={() => void onClick()}
        onKeyDown={onKeyDown}
        disabled={disabled || isBusy}
        aria-disabled={disabled || isBusy}
        aria-pressed={armed}
        aria-label={ariaLabel}
        title={disabled && disabledReason ? disabledReason : undefined}
        data-armed={armed ? 'true' : 'false'}
      >
        {isBusy ? 'Working…' : armed ? (confirmLabel ?? <>Confirm: {label}</>) : label}
      </button>
      {armed && (
        <button type="button" className="fl-btn fl-btn--ghost fl-btn--sm" onClick={disarm} aria-label="Cancel">
          Cancel
        </button>
      )}
      <span className="fl-sr-only" aria-live="polite">
        {armed ? 'Armed. Press again to confirm, or cancel.' : ''}
      </span>
    </span>
  )
}

/* ----------------------------------------------------------------------------
 * Dialog: modal with focus trap, Escape to close, focus restore, labelled by
 * its title. On the phone layout the CSS turns it into a bottom sheet.
 * ------------------------------------------------------------------------- */

const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'

export function Dialog({
  open,
  title,
  description,
  onClose,
  children,
  footer,
  tone,
  closeLabel = 'Close',
  size = 'md',
}: {
  open: boolean
  title: ReactNode
  description?: ReactNode
  onClose: () => void
  children: ReactNode
  footer?: ReactNode
  tone?: 'danger' | 'warn'
  closeLabel?: string
  size?: 'md' | 'lg'
}) {
  const id = useId()
  const panelRef = useRef<HTMLDivElement>(null)
  const restoreRef = useRef<HTMLElement | null>(null)
  const onCloseRef = useRef(onClose)
  onCloseRef.current = onClose

  useEffect(() => {
    if (!open) return
    restoreRef.current = document.activeElement as HTMLElement | null
    const panel = panelRef.current
    const first = panel?.querySelector<HTMLElement>('[data-autofocus]') ?? panel?.querySelector<HTMLElement>(FOCUSABLE)
    ;(first ?? panel)?.focus()
    const prevOverflow = document.body.style.overflow
    document.body.style.overflow = 'hidden'
    // Escape must work even when focus fell back to <body> (a control that
    // unmounted after running), so listen at document level too.
    const onDocKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation()
        onCloseRef.current()
      }
    }
    document.addEventListener('keydown', onDocKey)
    return () => {
      document.removeEventListener('keydown', onDocKey)
      document.body.style.overflow = prevOverflow
      restoreRef.current?.focus?.()
    }
  }, [open])

  const onKeyDown = (e: ReactKeyboardEvent<HTMLDivElement>) => {
    // Escape is handled once, at document level (see effect above).
    if (e.key !== 'Tab' || !panelRef.current) return
    const nodes = Array.from(panelRef.current.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(
      (n) => n.offsetParent !== null || n === document.activeElement,
    )
    if (nodes.length === 0) {
      e.preventDefault()
      return
    }
    const firstNode = nodes[0]
    const lastNode = nodes[nodes.length - 1]
    if (e.shiftKey && document.activeElement === firstNode) {
      e.preventDefault()
      lastNode.focus()
    } else if (!e.shiftKey && document.activeElement === lastNode) {
      e.preventDefault()
      firstNode.focus()
    }
  }

  if (!open) return null
  return (
    <div className="fl-dialog__backdrop" onMouseDown={(e) => e.target === e.currentTarget && onClose()}>
      <div
        ref={panelRef}
        className={`fl-dialog fl-dialog--${size} ${tone ? `fl-dialog--${tone}` : ''}`.trim()}
        role="dialog"
        aria-modal="true"
        aria-labelledby={`fl-dlg-title-${id}`}
        aria-describedby={description ? `fl-dlg-desc-${id}` : undefined}
        tabIndex={-1}
        onKeyDown={onKeyDown}
      >
        <header className="fl-dialog__head">
          <div>
            <h2 id={`fl-dlg-title-${id}`} className="fl-dialog__title">
              {title}
            </h2>
            {description && (
              <p id={`fl-dlg-desc-${id}`} className="fl-dialog__desc">
                {description}
              </p>
            )}
          </div>
          <button type="button" className="fl-btn fl-btn--ghost fl-btn--icon" onClick={onClose} aria-label={closeLabel}>
            ×
          </button>
        </header>
        <div className="fl-dialog__body">{children}</div>
        {footer && <footer className="fl-dialog__foot">{footer}</footer>}
      </div>
    </div>
  )
}

export function Field({
  label,
  hint,
  children,
  htmlFor,
}: {
  label: ReactNode
  hint?: ReactNode
  children: ReactNode
  htmlFor?: string
}) {
  return (
    <div className="fl-field">
      <label className="fl-field__label" htmlFor={htmlFor}>
        {label}
      </label>
      {children}
      {hint && <p className="fl-field__hint">{hint}</p>}
    </div>
  )
}
