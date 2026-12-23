// Prop-account simulation behind docs/v7/MOMENTUM_RESEARCH_2026-12-23.md ("Pass in 1 or 2 days").
// days: sorted "yymmdd" list. rec[day]: flat array lo,hi,close per held 30m bar, day P&L so far in 1/1000 R (lab5.pine, log rows "0:").
// One account starts on every day with a trade. Loss limits are checked before profit inside a bar. $250 per R per MNQ, $2 fees per round trip.
function simulate(days, rec, contracts, { mll, trail, dll = 0, target = 3000, cap = 0, edge = 0 }) {
  const U = 250 * contracts / 1000, fee = 2 * contracts, M = days.map(d => rec[d] || []);
  const pass = [], blown = [];
  for (let s = 0; s < M.length; s++) {
    if (!M[s].length) continue;
    let bal = 0, peak = 0, st = 0, i = s;
    const lock = trail === 'eod' ? 0 : 1e9;                 // the end-of-day trail stops at the starting balance
    for (; i < M.length; i++) {
      const a = M[i]; let day = 0;
      for (let k = 0; k < a.length; k += 3) {
        const lo = (a[k] - edge) * U, hi = (a[k + 1] - edge) * U, cl = (a[k + 2] - edge) * U;
        const lim = cap ? Math.min(cap, target - bal) : target - bal;
        const line = trail === 'intra' ? Math.max(peak, bal + Math.min(hi, lim + fee)) - mll : Math.min(peak - mll, lock);
        if (dll && lo <= -dll && bal - dll > line) { day = -dll; break; }
        if (bal + lo <= line) { st = -1; break; }
        if (hi >= lim + fee) { day = lim; if (trail === 'intra') peak = Math.max(peak, bal + lim); if (bal + lim >= target - 1e-6) st = 1; break; }
        if (trail === 'intra') peak = Math.max(peak, bal + hi);
        day = cl;
      }
      if (st) break;
      bal += day;
      if (trail === 'eod') peak = Math.max(peak, bal);
      if (bal <= Math.min(peak - mll, lock)) { st = -1; break; }
    }
    if (st) (st > 0 ? pass : blown).push(i - s + 1);
  }
  return { pass, blown };
}
module.exports = { simulate };
