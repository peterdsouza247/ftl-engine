package dev.tervin.ftl.eval;

import dev.tervin.ftl.api.Api;
import dev.tervin.ftl.model.Domain;

import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The engine.
 *
 * It contains no rule about any regulator. It implements eight primitives and
 * walks a ruleset. To change a limit, an authority, or a whole jurisdiction you
 * edit a JSON file and re-seal; you never touch this class. That is the point
 * of the exercise, and it is what a spreadsheet of hand-written conditionals
 * cannot give you.
 *
 * The primitives, and why these eight:
 *
 *   CUMULATIVE_WINDOW    sum of a measure over a rolling window
 *   CUMULATIVE_CALENDAR  sum over a calendar month or year
 *   MAX_SINGLE           one instance against a fixed ceiling
 *   TABLE_LOOKUP         ceiling from an n-dimensional table
 *   MIN_REST             rest floor, optionally tied to the preceding duty
 *   COUNT_LIMIT          count of things in a scope
 *   SEQUENCE             consecutive-run constraint
 *   DERIVED_VALUE        compute and return an attribute, no limit
 *
 * Every FDTL rule I have looked at across EASA, the FAA, the DGCA and typical
 * collective agreements reduces to one of these or a conjunction of them. If a
 * real rule does not fit, that is a signal to add a ninth primitive rather than
 * to special-case it here.
 */
public final class RuleEngine {

    private final Ruleset ruleset;

    public RuleEngine(Ruleset ruleset) { this.ruleset = ruleset; }

    public Api.EvaluationResponse evaluate(Api.EvaluationRequest req) {
        long t0 = System.nanoTime();
        List<Api.Violation> violations = new ArrayList<>();
        List<Api.ComputedValue> computed = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        if (ruleset.isReference()) {
            warnings.add("Ruleset '" + ruleset.id() + "' carries demonstration values, not any authority's limits. "
                    + "Do not use its output for operational decisions.");
        }

        Domain.Roster roster = req.roster();
        Api.EvaluationRequest.Options opt =
                req.options() == null ? Api.EvaluationRequest.Options.defaults() : req.options();

        Map<String, Domain.FlightLeg> legById = new HashMap<>();
        for (Domain.FlightLeg l : roster.legs()) legById.put(l.legId(), l);

        List<Domain.Duty> duties = new ArrayList<>(roster.duties());
        duties.sort(Comparator.comparing(Domain.Duty::reportTime));

        int evaluated = 0, skipped = 0;

        for (Object ro : ruleset.rules()) {
            String ruleId = Json.str(ro, "id");
            if (opt.onlyRuleIds() != null && !opt.onlyRuleIds().isEmpty() && !opt.onlyRuleIds().contains(ruleId)) { skipped++; continue; }
            if (opt.suppressRuleIds() != null && opt.suppressRuleIds().contains(ruleId)) { skipped++; continue; }

            Api.Severity sev = Api.Severity.valueOf(Json.str(ro, "severity"));
            if (!opt.includeWarnings() && (sev == Api.Severity.WARNING || sev == Api.Severity.INFO)) { skipped++; continue; }
            if (sev == Api.Severity.INFO && !opt.includeComputedValues()) { skipped++; continue; }

            evaluated++;
            String primitive = Json.str(ro, "primitive");
            switch (primitive) {
                case "CUMULATIVE_WINDOW"   -> cumulativeWindow(ro, roster, duties, legById, violations, computed);
                case "CUMULATIVE_CALENDAR" -> cumulativeCalendar(ro, roster, duties, legById, violations);
                case "MAX_SINGLE"          -> maxSingle(ro, duties, legById, violations);
                case "TABLE_LOOKUP"        -> tableLookup(ro, duties, legById, violations);
                case "MIN_REST"            -> minRest(ro, duties, violations);
                case "COUNT_LIMIT"         -> countLimit(ro, duties, legById, violations);
                case "SEQUENCE"            -> sequence(ro, roster, duties, violations);
                case "DERIVED_VALUE"       -> derivedValue(ro, roster, duties, legById, computed);
                default -> warnings.add("Unknown primitive '" + primitive + "' in rule " + ruleId + "; skipped.");
            }
            if (opt.failFast() && violations.stream().anyMatch(v -> v.severity() == Api.Severity.VIOLATION)) break;
        }

        return new Api.EvaluationResponse(
                req.requestId(), ruleset.id(), ruleset.version(), ruleset.sha256(),
                Instant.now(), violations, computed,
                new Api.EvaluationResponse.Stats(evaluated, skipped, duties.size(), roster.legs().size(),
                        (System.nanoTime() - t0) / 1_000_000),
                warnings);
    }

    /* ── measures ─────────────────────────────────────────────────────── */

    private double measureFor(String measure, Domain.Duty d, Map<String, Domain.FlightLeg> legs) {
        return switch (measure) {
            case "BLOCK_TIME"   -> d.legIds().stream()
                    .map(legs::get).filter(Objects::nonNull).filter(l -> !l.positioning())
                    .mapToDouble(l -> l.blockTime().toMinutes() / 60.0).sum();
            case "DUTY_TIME"    -> d.dutyLength().toMinutes() / 60.0;
            case "FDP_LENGTH"   -> d.fdpLength().toMinutes() / 60.0;
            case "SECTOR_COUNT" -> d.legIds().stream()
                    .map(legs::get).filter(Objects::nonNull).filter(l -> !l.positioning()).count();
            case "DUTY_COUNT"   -> 1.0;
            default -> 0.0;
        };
    }

    private boolean applies(Object rule, Domain.Duty d) {
        Map<String, Object> when = Json.obj(rule, "appliesWhen");
        if (when.isEmpty()) return true;
        List<Object> types = Json.arr(when, "dutyTypeIn");
        if (!types.isEmpty() && types.stream().noneMatch(t -> t.equals(d.type().name()))) return false;
        return true;
    }

    private boolean breaches(String op, double actual, double limit) {
        return switch (op == null ? "LTE" : op) {
            case "LTE" -> actual > limit + 1e-9;
            case "LT"  -> actual >= limit - 1e-9;
            case "GTE" -> actual < limit - 1e-9;
            case "GT"  -> actual <= limit + 1e-9;
            default -> false;
        };
    }

    /* ── primitives ───────────────────────────────────────────────────── */

    /**
     * Evaluated at every duty boundary rather than once at period end. A rolling
     * window checked only at the end of the period hides breaches that occurred
     * and cleared inside it, which is the classic bug in this domain.
     */
    private void cumulativeWindow(Object rule, Domain.Roster roster, List<Domain.Duty> duties,
                                  Map<String, Domain.FlightLeg> legs,
                                  List<Api.Violation> out, List<Api.ComputedValue> computed) {
        int days = Json.num(Json.obj(rule, "window"), "days").intValue();
        double limit = Json.num(rule, "limit");
        String measure = Json.str(rule, "measure");
        String op = Json.str(rule, "operator");

        for (Domain.Duty anchor : duties) {
            Instant end = anchor.releaseTime();
            Instant start = end.minus(days, ChronoUnit.DAYS);
            double total = 0;
            for (Domain.Duty d : duties) {
                if (!d.releaseTime().isBefore(start) && !d.releaseTime().isAfter(end)) {
                    total += measureFor(measure, d, legs);
                }
            }
            if (breaches(op, total, limit)) {
                out.add(violation(rule, Domain.Scope.CREW, roster.crew().crewId(), total, limit, start, end,
                        Map.of("windowDays", days, "anchorDuty", anchor.dutyId())));
                return;   // one finding per rule per roster; the first breach is the actionable one
            }
        }
    }

    private void cumulativeCalendar(Object rule, Domain.Roster roster, List<Domain.Duty> duties,
                                    Map<String, Domain.FlightLeg> legs, List<Api.Violation> out) {
        String type = Json.str(Json.obj(rule, "window"), "type");
        double limit = Json.num(rule, "limit");
        String measure = Json.str(rule, "measure");
        String op = Json.str(rule, "operator");

        Map<String, Double> buckets = new LinkedHashMap<>();
        for (Domain.Duty d : duties) {
            ZonedDateTime z = d.releaseTime().atZone(ZoneOffset.UTC);
            String key = "CALENDAR_YEAR".equals(type)
                    ? String.valueOf(z.getYear())
                    : z.getYear() + "-" + String.format("%02d", z.getMonthValue());
            buckets.merge(key, measureFor(measure, d, legs), Double::sum);
        }
        for (Map.Entry<String, Double> e : buckets.entrySet()) {
            if (breaches(op, e.getValue(), limit)) {
                out.add(violation(rule, Domain.Scope.CREW, roster.crew().crewId(), e.getValue(), limit,
                        null, null, Map.of("period", e.getKey(), "windowLabel", e.getKey())));
            }
        }
    }

    private void maxSingle(Object rule, List<Domain.Duty> duties, Map<String, Domain.FlightLeg> legs,
                           List<Api.Violation> out) {
        double limit = Json.num(rule, "limit");
        String measure = Json.str(rule, "measure");
        String op = Json.str(rule, "operator");
        for (Domain.Duty d : duties) {
            if (!applies(rule, d)) continue;
            double actual = measureFor(measure, d, legs);
            if (breaches(op, actual, limit)) {
                out.add(violation(rule, Domain.Scope.DUTY, d.dutyId(), actual, limit,
                        d.reportTime(), d.releaseTime(), Map.of()));
            }
        }
    }

    /**
     * The highest-value primitive. Every major authority expresses maximum FDP
     * as a table keyed on report time and sector count, and those tables are
     * where amendments land. Holding them as data means an amendment is an edit
     * and a re-seal rather than a release.
     */
    private void tableLookup(Object rule, List<Domain.Duty> duties, Map<String, Domain.FlightLeg> legs,
                             List<Api.Violation> out) {
        List<Object> dims = Json.arr(rule, "dimensions");
        List<Object> table = Json.arr(rule, "table");
        String measure = Json.str(rule, "measure");
        String op = Json.str(rule, "operator");

        for (Domain.Duty d : duties) {
            if (!applies(rule, d)) continue;

            int row = bandIndex(dims.get(0), d, legs);
            int col = dims.size() > 1 ? bandIndex(dims.get(1), d, legs) : 0;
            if (row < 0 || col < 0) continue;

            @SuppressWarnings("unchecked")
            List<Object> rowVals = (List<Object>) table.get(row);
            double limit = ((Number) rowVals.get(col)).doubleValue();
            double actual = measureFor(measure, d, legs);

            if (breaches(op, actual, limit)) {
                String rowLabel = Json.str((Map<?, ?>) Json.arr(dims.get(0), "bands").get(row), "label");
                String colLabel = dims.size() > 1
                        ? Json.str((Map<?, ?>) Json.arr(dims.get(1), "bands").get(col), "label") : "";
                out.add(violation(rule, Domain.Scope.DUTY, d.dutyId(), actual, limit,
                        d.fdpStart(), d.fdpEnd(),
                        Map.of("reportBand", rowLabel, "sectors", colLabel)));
            }
        }
    }

    private int bandIndex(Object dim, Domain.Duty d, Map<String, Domain.FlightLeg> legs) {
        String source = Json.str(dim, "source");
        List<Object> bands = Json.arr(dim, "bands");
        if ("REPORT_LOCAL_HOUR".equals(source)) {
            ZonedDateTime z = d.reportTime().atZone(ZoneOffset.UTC);   // local-time mapping belongs in a later version
            double h = z.getHour() + z.getMinute() / 60.0;
            for (int b = 0; b < bands.size(); b++) {
                Object band = bands.get(b);
                double from = Json.num(band, "fromHour"), to = Json.num(band, "toHour");
                boolean wraps = Json.bool(band, "wrapsMidnight", false);
                if (wraps ? (h >= from || h < to) : (h >= from && h < to)) return b;
            }
            return -1;
        }
        if ("SECTOR_COUNT".equals(source)) {
            int n = (int) measureFor("SECTOR_COUNT", d, legs);
            for (int b = 0; b < bands.size(); b++) {
                if (n <= Json.num(bands.get(b), "maxValue")) return b;
            }
            return bands.size() - 1;
        }
        return -1;
    }

    /**
     * Most authorities express minimum rest as the greater of a fixed figure and
     * the length of the preceding duty. A plain numeric comparison silently
     * drops the second limb, so it is modelled explicitly.
     */
    private void minRest(Object rule, List<Domain.Duty> duties, List<Api.Violation> out) {
        double floor = Json.num(rule, "limit");
        boolean tied = Json.bool(rule, "atLeastAsLongAsPrecedingDuty", false);
        for (int k = 1; k < duties.size(); k++) {
            Domain.Duty prev = duties.get(k - 1), cur = duties.get(k);
            double rest = Duration.between(prev.releaseTime(), cur.reportTime()).toMinutes() / 60.0;
            double required = floor;
            if (tied) required = Math.max(required, prev.dutyLength().toMinutes() / 60.0);
            if (rest < required - 1e-9) {
                out.add(violation(rule, Domain.Scope.DUTY, cur.dutyId(), rest, required,
                        prev.releaseTime(), cur.reportTime(),
                        Map.of("precedingDuty", prev.dutyId(),
                               "requiredBecause", tied && required > floor ? "preceding duty length" : "fixed minimum")));
            }
        }
    }

    private void countLimit(Object rule, List<Domain.Duty> duties, Map<String, Domain.FlightLeg> legs,
                            List<Api.Violation> out) {
        double limit = Json.num(rule, "limit");
        String measure = Json.str(rule, "measure");
        String op = Json.str(rule, "operator");
        for (Domain.Duty d : duties) {
            if (!applies(rule, d)) continue;
            double n = measureFor(measure, d, legs);
            if (breaches(op, n, limit)) {
                out.add(violation(rule, Domain.Scope.DUTY, d.dutyId(), n, limit,
                        d.reportTime(), d.releaseTime(), Map.of()));
            }
        }
    }

    /** Consecutive-run constraints, the shape most often written into an agreement rather than a regulation. */
    private void sequence(Object rule, Domain.Roster roster, List<Domain.Duty> duties, List<Api.Violation> out) {
        double limit = Json.num(rule, "limit");
        String op = Json.str(rule, "operator");

        Set<LocalDate> days = new TreeSet<>();
        for (Domain.Duty d : duties) days.add(d.reportTime().atZone(ZoneOffset.UTC).toLocalDate());

        LocalDate runStart = null, prev = null;
        int run = 0;
        for (LocalDate day : days) {
            if (prev != null && prev.plusDays(1).equals(day)) {
                run++;
            } else {
                run = 1; runStart = day;
            }
            prev = day;
            if (breaches(op, run, limit)) {
                out.add(violation(rule, Domain.Scope.ROSTER, roster.rosterId(), run, limit,
                        runStart.atStartOfDay(ZoneOffset.UTC).toInstant(),
                        day.atStartOfDay(ZoneOffset.UTC).toInstant(),
                        Map.of("consecutiveDays", run)));
                return;
            }
        }
    }

    /** No limit. Computes an attribute and hands it back, which is the custom-attribute case. */
    private void derivedValue(Object rule, Domain.Roster roster, List<Domain.Duty> duties,
                              Map<String, Domain.FlightLeg> legs, List<Api.ComputedValue> out) {
        String attr = Json.str(rule, "attribute");
        String measure = Json.str(rule, "measure");
        String unit = Json.str(rule, "unit");
        String ruleId = Json.str(rule, "id");
        Map<String, Object> win = Json.obj(rule, "window");
        String wtype = Json.str(win, "type");

        if ("CALENDAR_DAY".equals(wtype)) {
            Map<LocalDate, Double> byDay = new TreeMap<>();
            Map<LocalDate, String> anchor = new HashMap<>();
            for (Domain.Duty d : duties) {
                LocalDate day = d.reportTime().atZone(ZoneOffset.UTC).toLocalDate();
                byDay.merge(day, measureFor(measure, d, legs), Double::sum);
                anchor.putIfAbsent(day, d.dutyId());
            }
            byDay.forEach((day, v) -> out.add(new Api.ComputedValue(
                    attr, Domain.Scope.DUTY, anchor.get(day), round(v), unit, ruleId,
                    day.atStartOfDay(ZoneOffset.UTC).toInstant(),
                    day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant())));
            return;
        }

        if ("ROLLING_DAYS".equals(wtype) && !duties.isEmpty()) {
            int days = Json.num(win, "days").intValue();
            Instant end = duties.get(duties.size() - 1).releaseTime();
            Instant start = end.minus(days, ChronoUnit.DAYS);
            double total = 0;
            for (Domain.Duty d : duties) {
                if (!d.releaseTime().isBefore(start) && !d.releaseTime().isAfter(end)) {
                    total += measureFor(measure, d, legs);
                }
            }
            out.add(new Api.ComputedValue(attr, Domain.Scope.CREW, roster.crew().crewId(),
                    round(total), unit, ruleId, start, end));
        }
    }

    /* ── helpers ──────────────────────────────────────────────────────── */

    private Api.Violation violation(Object rule, Domain.Scope scope, String subjectId,
                                    double actual, double limit,
                                    Instant from, Instant to, Map<String, Object> ctx) {
        String template = Json.str(rule, "message");
        String msg = template == null ? Json.str(rule, "title") : template;
        msg = msg.replace("{actual}", fmt(actual))
                 .replace("{limit}", fmt(limit))
                 .replace("{subjectId}", subjectId == null ? "" : subjectId)
                 .replace("{windowStart}", from == null ? "" : from.toString())
                 .replace("{windowEnd}", to == null ? "" : to.toString());
        for (Map.Entry<String, Object> e : ctx.entrySet()) {
            msg = msg.replace("{" + e.getKey() + "}", String.valueOf(e.getValue()));
        }
        return new Api.Violation(
                Json.str(rule, "id"), Json.str(rule, "ref"), Json.str(rule, "regulatoryBasis"),
                scope, subjectId, Api.Severity.valueOf(Json.str(rule, "severity")),
                msg, round(actual), round(limit), Json.str(rule, "unit"), from, to, ctx);
    }

    private static double round(double d) { return Math.round(d * 100.0) / 100.0; }
    private static String fmt(double d) {
        return d == Math.floor(d) ? String.valueOf((long) d) : String.valueOf(round(d));
    }
}
