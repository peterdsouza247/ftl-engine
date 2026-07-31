/* ══════════════════════════════════════════════════════════════════════
   ftl-engine, browser evaluator.

   A second implementation of the eight primitives, in JavaScript, because
   GitHub Pages cannot run a JVM and a demo that only replays canned output
   is not a demo of a rule engine.

   Two implementations of one specification drift unless something stops
   them. web/fixtures.json holds the authoritative Java output for five
   scenarios; this file must reproduce it exactly, the page diffs the two on
   load, and tools/conformance.mjs fails the build on any difference.

   That is the same argument made to an airline running this alongside ODM,
   applied to the demo itself. If the two engines here agree, the claim is
   demonstrated rather than asserted.

   Java source of truth: engine/src/main/java/dev/tervin/ftl/eval/RuleEngine.java
   ══════════════════════════════════════════════════════════════════════ */

const HOUR = 3600000, MIN = 60000, DAY = 86400000;

const round2 = (d) => Math.round(d * 100) / 100;
const fmt = (d) => (d === Math.floor(d) ? String(d) : String(round2(d)));

function breaches(op, actual, limit) {
  switch (op || 'LTE') {
    case 'LTE': return actual > limit + 1e-9;
    case 'LT':  return actual >= limit - 1e-9;
    case 'GTE': return actual < limit - 1e-9;
    case 'GT':  return actual <= limit + 1e-9;
    default:    return false;
  }
}

/* ── the scenario generator, mirroring dev.tervin.ftl.Fixtures.build ──
   Both engines must evaluate byte-identical rosters, or a diff tells you
   nothing about the evaluators. */
export function buildRoster({ days, sectorsPerDay, peakSectors, restHours }) {
  const crew = { crewId: 'CRW-4471', homeBase: 'GOI', role: 'FO' };
  const legs = [], duties = [];
  const day0 = Date.parse('2026-06-01T00:00:00Z');
  let cursorRelease = null;

  for (let d = 0; d < days; d++) {
    const report = d === 0 ? day0 + 5 * HOUR : cursorRelease + restHours * HOUR;
    const sectors = (d === 3 && peakSectors > sectorsPerDay) ? peakSectors : sectorsPerDay;
    const legIds = [];
    let c = report + HOUR;
    for (let s = 0; s < sectors; s++) {
      const id = `LEG-${d}-${s}`;
      const off = c, on = c + 95 * MIN;
      legs.push({ legId: id, flightNumber: 'TV' + (100 + s), departureAirport: 'GOI',
                  arrivalAirport: 'BOM', start: off, end: on, positioning: false });
      legIds.push(id);
      c = on + 45 * MIN;
    }
    const fdpEnd = c, release = fdpEnd + 30 * MIN;
    duties.push({ dutyId: `DTY-${d}`, crewId: crew.crewId, type: 'FLIGHT',
                  reportTime: report, releaseTime: release, fdpStart: report, fdpEnd,
                  reportAirport: 'GOI', legIds });
    cursorRelease = release;
  }
  return { rosterId: 'ROS-2026-06', crew, duties, legs };
}

/* ── measures ── */
function measureFor(measure, duty, legById) {
  switch (measure) {
    case 'BLOCK_TIME':
      return duty.legIds.map((id) => legById[id]).filter((l) => l && !l.positioning)
        .reduce((a, l) => a + (l.end - l.start) / MIN / 60, 0);
    case 'DUTY_TIME':  return (duty.releaseTime - duty.reportTime) / MIN / 60;
    case 'FDP_LENGTH': return (duty.fdpEnd - duty.fdpStart) / MIN / 60;
    case 'SECTOR_COUNT':
      return duty.legIds.map((id) => legById[id]).filter((l) => l && !l.positioning).length;
    case 'DUTY_COUNT': return 1;
    default: return 0;
  }
}

function applies(rule, duty) {
  const when = rule.appliesWhen;
  if (!when) return true;
  if (when.dutyTypeIn && when.dutyTypeIn.length && !when.dutyTypeIn.includes(duty.type)) return false;
  return true;
}

function message(rule, subjectId, actual, limit, from, to, ctx) {
  let m = rule.message || rule.title;
  m = m.replace('{actual}', fmt(actual))
       .replace('{limit}', fmt(limit))
       .replace('{subjectId}', subjectId || '')
       .replace('{windowStart}', from ? new Date(from).toISOString().replace('.000Z', 'Z') : '')
       .replace('{windowEnd}', to ? new Date(to).toISOString().replace('.000Z', 'Z') : '');
  for (const [k, v] of Object.entries(ctx || {})) m = m.replace(`{${k}}`, String(v));
  return m;
}

function violation(rule, scope, subjectId, actual, limit, from, to, ctx) {
  return {
    ruleId: rule.id, ruleRef: rule.ref, regulatoryBasis: rule.regulatoryBasis,
    scope, subjectId, severity: rule.severity,
    message: message(rule, subjectId, actual, limit, from, to, ctx),
    actual: round2(actual), limit: round2(limit), unit: rule.unit,
    windowStart: from, windowEnd: to, context: ctx || {},
  };
}

const utcDate = (ms) => new Date(ms).toISOString().slice(0, 10);

/* ── primitives ── */

function cumulativeWindow(rule, roster, duties, legById, out) {
  const days = rule.window.days, limit = rule.limit;
  for (const anchor of duties) {
    const end = anchor.releaseTime, start = end - days * DAY;
    let total = 0;
    for (const d of duties) {
      if (d.releaseTime >= start && d.releaseTime <= end) total += measureFor(rule.measure, d, legById);
    }
    if (breaches(rule.operator, total, limit)) {
      out.push(violation(rule, 'CREW', roster.crew.crewId, total, limit, start, end,
        { windowDays: days, anchorDuty: anchor.dutyId }));
      return;   // one finding per rule; the first breach is the actionable one
    }
  }
}

function cumulativeCalendar(rule, roster, duties, legById, out) {
  const type = rule.window.type, limit = rule.limit;
  const buckets = new Map();
  for (const d of duties) {
    const dt = new Date(d.releaseTime);
    const key = type === 'CALENDAR_YEAR'
      ? String(dt.getUTCFullYear())
      : `${dt.getUTCFullYear()}-${String(dt.getUTCMonth() + 1).padStart(2, '0')}`;
    buckets.set(key, (buckets.get(key) || 0) + measureFor(rule.measure, d, legById));
  }
  for (const [key, val] of buckets) {
    if (breaches(rule.operator, val, limit)) {
      out.push(violation(rule, 'CREW', roster.crew.crewId, val, limit, null, null,
        { period: key, windowLabel: key }));
    }
  }
}

function maxSingle(rule, duties, legById, out) {
  for (const d of duties) {
    if (!applies(rule, d)) continue;
    const actual = measureFor(rule.measure, d, legById);
    if (breaches(rule.operator, actual, rule.limit)) {
      out.push(violation(rule, 'DUTY', d.dutyId, actual, rule.limit, d.reportTime, d.releaseTime, {}));
    }
  }
}

function bandIndex(dim, duty, legById) {
  if (dim.source === 'REPORT_LOCAL_HOUR') {
    const dt = new Date(duty.reportTime);
    const h = dt.getUTCHours() + dt.getUTCMinutes() / 60;
    for (let b = 0; b < dim.bands.length; b++) {
      const { fromHour: f, toHour: t, wrapsMidnight } = dim.bands[b];
      if (wrapsMidnight ? (h >= f || h < t) : (h >= f && h < t)) return b;
    }
    return -1;
  }
  if (dim.source === 'SECTOR_COUNT') {
    const n = measureFor('SECTOR_COUNT', duty, legById);
    for (let b = 0; b < dim.bands.length; b++) if (n <= dim.bands[b].maxValue) return b;
    return dim.bands.length - 1;
  }
  return -1;
}

function tableLookup(rule, duties, legById, out) {
  for (const d of duties) {
    if (!applies(rule, d)) continue;
    const row = bandIndex(rule.dimensions[0], d, legById);
    const col = rule.dimensions.length > 1 ? bandIndex(rule.dimensions[1], d, legById) : 0;
    if (row < 0 || col < 0) continue;
    const limit = rule.table[row][col];
    const actual = measureFor(rule.measure, d, legById);
    if (breaches(rule.operator, actual, limit)) {
      out.push(violation(rule, 'DUTY', d.dutyId, actual, limit, d.fdpStart, d.fdpEnd, {
        reportBand: rule.dimensions[0].bands[row].label,
        sectors: rule.dimensions.length > 1 ? rule.dimensions[1].bands[col].label : '',
      }));
    }
  }
}

function minRest(rule, duties, out) {
  const floor = rule.limit, tied = rule.atLeastAsLongAsPrecedingDuty === true;
  for (let k = 1; k < duties.length; k++) {
    const prev = duties[k - 1], cur = duties[k];
    const rest = (cur.reportTime - prev.releaseTime) / MIN / 60;
    let required = floor;
    if (tied) required = Math.max(required, (prev.releaseTime - prev.reportTime) / MIN / 60);
    if (rest < required - 1e-9) {
      out.push(violation(rule, 'DUTY', cur.dutyId, rest, required, prev.releaseTime, cur.reportTime, {
        precedingDuty: prev.dutyId,
        requiredBecause: tied && required > floor ? 'preceding duty length' : 'fixed minimum',
      }));
    }
  }
}

function countLimit(rule, duties, legById, out) {
  for (const d of duties) {
    if (!applies(rule, d)) continue;
    const n = measureFor(rule.measure, d, legById);
    if (breaches(rule.operator, n, rule.limit)) {
      out.push(violation(rule, 'DUTY', d.dutyId, n, rule.limit, d.reportTime, d.releaseTime, {}));
    }
  }
}

function sequence(rule, roster, duties, out) {
  const days = [...new Set(duties.map((d) => utcDate(d.reportTime)))].sort();
  let run = 0, runStart = null, prev = null;
  for (const day of days) {
    if (prev && Date.parse(prev + 'T00:00:00Z') + DAY === Date.parse(day + 'T00:00:00Z')) run++;
    else { run = 1; runStart = day; }
    prev = day;
    if (breaches(rule.operator, run, rule.limit)) {
      out.push(violation(rule, 'ROSTER', roster.rosterId, run, rule.limit,
        Date.parse(runStart + 'T00:00:00Z'), Date.parse(day + 'T00:00:00Z'),
        { consecutiveDays: run }));
      return;
    }
  }
}

function derivedValue(rule, roster, duties, legById, out) {
  const w = rule.window || {};
  if (w.type === 'CALENDAR_DAY') {
    const byDay = new Map(), anchor = new Map();
    for (const d of duties) {
      const day = utcDate(d.reportTime);
      byDay.set(day, (byDay.get(day) || 0) + measureFor(rule.measure, d, legById));
      if (!anchor.has(day)) anchor.set(day, d.dutyId);
    }
    for (const day of [...byDay.keys()].sort()) {
      out.push({ attribute: rule.attribute, scope: 'DUTY', subjectId: anchor.get(day),
        value: round2(byDay.get(day)), unit: rule.unit, ruleId: rule.id,
        windowStart: Date.parse(day + 'T00:00:00Z'), windowEnd: Date.parse(day + 'T00:00:00Z') + DAY });
    }
    return;
  }
  if (w.type === 'ROLLING_DAYS' && duties.length) {
    const end = duties[duties.length - 1].releaseTime, start = end - w.days * DAY;
    let total = 0;
    for (const d of duties) if (d.releaseTime >= start && d.releaseTime <= end) total += measureFor(rule.measure, d, legById);
    out.push({ attribute: rule.attribute, scope: 'CREW', subjectId: roster.crew.crewId,
      value: round2(total), unit: rule.unit, ruleId: rule.id, windowStart: start, windowEnd: end });
  }
}

/* ── the engine ── */
export function evaluate(ruleset, roster, options = {}) {
  const t0 = performance.now();
  const opt = { includeWarnings: true, includeComputedValues: true, suppressRuleIds: [], ...options };
  const violations = [], computedValues = [], warnings = [];

  if (ruleset.ruleset.authoringStatus === 'reference' || ruleset.ruleset.authority === 'NONE') {
    warnings.push(`Ruleset '${ruleset.ruleset.id}' carries demonstration values, not any authority's limits. `
      + 'Do not use its output for operational decisions.');
  }

  const legById = Object.fromEntries(roster.legs.map((l) => [l.legId, l]));
  const duties = [...roster.duties].sort((a, b) => a.reportTime - b.reportTime);
  let evaluated = 0, skipped = 0;

  for (const rule of ruleset.rules) {
    if (opt.suppressRuleIds.includes(rule.id)) { skipped++; continue; }
    if (!opt.includeWarnings && (rule.severity === 'WARNING' || rule.severity === 'INFO')) { skipped++; continue; }
    if (rule.severity === 'INFO' && !opt.includeComputedValues) { skipped++; continue; }
    evaluated++;
    switch (rule.primitive) {
      case 'CUMULATIVE_WINDOW':   cumulativeWindow(rule, roster, duties, legById, violations); break;
      case 'CUMULATIVE_CALENDAR': cumulativeCalendar(rule, roster, duties, legById, violations); break;
      case 'MAX_SINGLE':          maxSingle(rule, duties, legById, violations); break;
      case 'TABLE_LOOKUP':        tableLookup(rule, duties, legById, violations); break;
      case 'MIN_REST':            minRest(rule, duties, violations); break;
      case 'COUNT_LIMIT':         countLimit(rule, duties, legById, violations); break;
      case 'SEQUENCE':            sequence(rule, roster, duties, violations); break;
      case 'DERIVED_VALUE':       derivedValue(rule, roster, duties, legById, computedValues); break;
      default: warnings.push(`Unknown primitive '${rule.primitive}' in rule ${rule.id}; skipped.`);
    }
  }

  return {
    rulesetId: ruleset.ruleset.id,
    rulesetVersion: ruleset.ruleset.version,
    violations, computedValues, warnings,
    hasHardViolations: violations.some((v) => v.severity === 'VIOLATION'),
    stats: { rulesEvaluated: evaluated, rulesSkipped: skipped,
             dutiesExamined: duties.length, legsExamined: roster.legs.length,
             elapsedMillis: Math.round(performance.now() - t0) },
  };
}

/* SHA-256 over the exact ruleset bytes, matching what the Java loader computes. */
export async function sha256(bytes) {
  const d = await crypto.subtle.digest('SHA-256', bytes);
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, '0')).join('');
}
