import type { ChangeLogEntry } from '../../types/fleet'
import { ago, clock } from './fleetLogic'
import { Mono, Panel } from './ui'

export interface ChangeLogProps {
  changes: ChangeLogEntry[]
  now: number
}

function fields(entry: ChangeLogEntry): string[] {
  return Array.from(new Set([...Object.keys(entry.before ?? {}), ...Object.keys(entry.after ?? {})]))
}

function show(v: unknown): string {
  if (v === null || v === undefined) return '—'
  return String(v)
}

/** Spec 7.7: ~/topstep-trading/account_changes.log via GET /api/changes. */
export default function ChangeLog({ changes, now }: ChangeLogProps) {
  const sorted = (Array.isArray(changes) ? [...changes] : []).sort((x, y) => Date.parse(y.at) - Date.parse(x.at))
  return (
    <Panel
      className="fl-changelog"
      title="Change log"
      subtitle="Who changed what, when · account_changes.log"
      footer={<span className="fl-asof">as of {clock(now)}</span>}
    >
      {sorted.length === 0 ? (
        <p className="fl-muted">No changes recorded.</p>
      ) : (
        <div className="fl-table-wrap">
          <table className="fl-table">
            <thead>
              <tr>
                <th scope="col">When</th>
                <th scope="col">Who</th>
                <th scope="col">Account</th>
                <th scope="col">Change</th>
              </tr>
            </thead>
            <tbody>
              {sorted.map((c, i) => (
                <tr key={`${c.at}-${c.account}-${i}`}>
                  <td>
                    <Mono title={c.at}>{clock(c.at)}</Mono>
                    <br />
                    <span className="fl-muted fl-small">{ago(c.at, now)}</span>
                  </td>
                  <td>{c.who}</td>
                  <td><span className="fl-account__key">{c.account}</span></td>
                  <td>
                    {fields(c).length === 0 ? (
                      <span className="fl-muted">(no fields)</span>
                    ) : (
                      <ul className="fl-diff">
                        {fields(c).map((f) => (
                          <li key={f}>
                            <span className="fl-muted">{f}:</span> <Mono>{show((c.before ?? {})[f])}</Mono>
                            <span className="fl-muted"> → </span>
                            <Mono><strong>{show((c.after ?? {})[f])}</strong></Mono>
                          </li>
                        ))}
                      </ul>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </Panel>
  )
}
