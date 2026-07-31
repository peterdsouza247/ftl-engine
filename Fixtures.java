package dev.tervin.ftl;

import dev.tervin.ftl.api.Api;
import dev.tervin.ftl.eval.RuleEngine;
import dev.tervin.ftl.eval.Ruleset;
import dev.tervin.ftl.model.Domain;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Emits conformance fixtures.
 *
 * GitHub Pages cannot run a JVM, so the browser demo carries a second
 * implementation of the same eight primitives in JavaScript. Two implementations
 * of one specification will drift unless something forces them not to.
 *
 * This writes the authoritative Java output for a set of named scenarios. The
 * browser replays the same scenarios through the JS evaluator and diffs, and
 * tools/conformance.mjs fails the build on any difference. So the demo does not
 * merely claim the engines agree; it demonstrates it on every page load, which
 * is the same argument made to a customer running this alongside ODM.
 *
 *   java -cp build/classes dev.tervin.ftl.Fixtures rules/ruleset.reference.v1.json web/fixtures.json
 */
public final class Fixtures {

    public static void main(String[] args) throws Exception {
        Path rulesetPath = Path.of(args.length > 0 ? args[0] : "rules/ruleset.reference.v1.json");
        Path out = Path.of(args.length > 1 ? args[1] : "web/fixtures.json");

        Ruleset rs = Ruleset.load(rulesetPath);
        RuleEngine engine = new RuleEngine(rs);

        List<Scenario> scenarios = List.of(
                new Scenario("clean", "A compliant week",
                        "Four duties, three sectors each, generous rest. Nothing should fire.",
                        4, 3, 3, 14),
                new Scenario("long-day", "One overlong duty",
                        "Seven sectors on day four pushes duty and FDP past their ceilings.",
                        5, 3, 7, 14),
                new Scenario("short-rest", "Insufficient rest",
                        "Rest cut to seven hours, below both the fixed floor and the preceding duty length.",
                        4, 3, 3, 7),
                new Scenario("consecutive", "Too many consecutive days",
                        "Eight consecutive duty days against a maximum of six.",
                        8, 3, 3, 14),
                new Scenario("compound", "Several breaches at once",
                        "The demo roster: a long run, an overloaded day, and a tight turnaround.",
                        8, 3, 7, 7)
        );

        StringBuilder j = new StringBuilder();
        j.append("{\n");
        j.append("  \"generatedBy\": \"dev.tervin.ftl.Fixtures\",\n");
        j.append("  \"generatedOn\": \"").append(Instant.now()).append("\",\n");
        j.append("  \"note\": \"Authoritative output from the Java engine. The browser evaluator must reproduce this exactly.\",\n");
        j.append("  \"ruleset\": {\n")
         .append("    \"id\": ").append(q(rs.id())).append(",\n")
         .append("    \"version\": ").append(q(rs.version())).append(",\n")
         .append("    \"sha256\": ").append(q(rs.sha256())).append(",\n")
         .append("    \"authoringStatus\": ").append(q(rs.authoringStatus())).append("\n")
         .append("  },\n");
        j.append("  \"scenarios\": [\n");

        for (int k = 0; k < scenarios.size(); k++) {
            Scenario sc = scenarios.get(k);
            Domain.Roster roster = build(sc);
            Api.EvaluationRequest req = new Api.EvaluationRequest(
                    "req-" + sc.id, roster.crew().crewId(), roster.rosterId(), roster,
                    rs.id(), rs.version(),
                    Map.of("daily_flying_hours", 0.0),
                    Api.EvaluationRequest.Options.defaults());
            Api.EvaluationResponse res = engine.evaluate(req);

            j.append("    {\n")
             .append("      \"id\": ").append(q(sc.id)).append(",\n")
             .append("      \"title\": ").append(q(sc.title)).append(",\n")
             .append("      \"description\": ").append(q(sc.description)).append(",\n")
             .append("      \"params\": { \"days\": ").append(sc.days)
             .append(", \"sectorsPerDay\": ").append(sc.sectors)
             .append(", \"peakSectors\": ").append(sc.peakSectors)
             .append(", \"restHours\": ").append(sc.restHours).append(" },\n")
             .append("      \"request\": ").append(requestJson(req, 6)).append(",\n")
             .append("      \"response\": ").append(responseJson(res, 6)).append("\n")
             .append("    }").append(k < scenarios.size() - 1 ? "," : "").append("\n");
        }
        j.append("  ]\n}\n");

        Files.createDirectories(out.getParent());
        Files.writeString(out, j.toString());
        System.out.println("wrote " + out + " (" + scenarios.size() + " scenarios, ruleset " + rs.sha256().substring(0, 12) + "\u2026)");
        for (Scenario sc : scenarios) {
            Api.EvaluationResponse r = engine.evaluate(new Api.EvaluationRequest(
                    "x", "x", "x", build(sc), rs.id(), rs.version(), Map.of(),
                    Api.EvaluationRequest.Options.defaults()));
            System.out.printf("  %-12s %d violations, %d computed values%n",
                    sc.id, r.violations().size(), r.computedValues().size());
        }
    }

    record Scenario(String id, String title, String description,
                    int days, int sectors, int peakSectors, int restHours) {}

    /**
     * Scenario generator. The browser carries an identical generator so that
     * both engines evaluate byte-identical rosters; otherwise a diff would tell
     * you nothing about the evaluators.
     */
    static Domain.Roster build(Scenario sc) {
        Domain.CrewMember crew = new Domain.CrewMember("CRW-4471", "GOI", "FO", Map.of());
        List<Domain.FlightLeg> legs = new ArrayList<>();
        List<Domain.Duty> duties = new ArrayList<>();
        Instant day0 = Instant.parse("2026-06-01T00:00:00Z");
        Instant cursorRelease = null;

        for (int d = 0; d < sc.days; d++) {
            Instant report = (d == 0)
                    ? day0.plus(Duration.ofHours(5))
                    : cursorRelease.plus(Duration.ofHours(sc.restHours));
            int sectors = (d == 3 && sc.peakSectors > sc.sectors) ? sc.peakSectors : sc.sectors;
            List<String> legIds = new ArrayList<>();
            Instant c = report.plus(Duration.ofHours(1));
            for (int s = 0; s < sectors; s++) {
                String id = "LEG-" + d + "-" + s;
                Instant off = c, on = c.plus(Duration.ofMinutes(95));
                legs.add(new Domain.FlightLeg(id, "TV" + (100 + s), "GOI", "BOM",
                        off, on, off, on, false, false, Map.of()));
                legIds.add(id);
                c = on.plus(Duration.ofMinutes(45));
            }
            Instant fdpEnd = c;
            Instant release = fdpEnd.plus(Duration.ofMinutes(30));
            duties.add(new Domain.Duty("DTY-" + d, crew.crewId(), Domain.DutyType.FLIGHT,
                    report, release, report, fdpEnd, "GOI",
                    Domain.Acclimatisation.ACCLIMATISED, legIds, Map.of()));
            cursorRelease = release;
        }
        return new Domain.Roster("ROS-2026-06", crew, day0,
                day0.plus(Duration.ofDays(30)), duties, legs, List.of());
    }

    /* ── serialisation ── */

    static String requestJson(Api.EvaluationRequest r, int ind) {
        String p = " ".repeat(ind), p2 = " ".repeat(ind + 2);
        StringBuilder b = new StringBuilder("{\n");
        b.append(p2).append("\"requestId\": ").append(q(r.requestId())).append(",\n");
        b.append(p2).append("\"crewId\": ").append(q(r.crewId())).append(",\n");
        b.append(p2).append("\"rosterId\": ").append(q(r.rosterId())).append(",\n");
        b.append(p2).append("\"rulesetId\": ").append(q(r.rulesetId())).append(",\n");
        b.append(p2).append("\"rulesetVersion\": ").append(q(r.rulesetVersion())).append(",\n");
        b.append(p2).append("\"customAttributes\": { \"daily_flying_hours\": 0.0 },\n");
        b.append(p2).append("\"roster\": {\n");
        b.append(p2).append("  \"dutyCount\": ").append(r.roster().duties().size()).append(",\n");
        b.append(p2).append("  \"legCount\": ").append(r.roster().legs().size()).append(",\n");
        b.append(p2).append("  \"duties\": [\n");
        List<Domain.Duty> ds = r.roster().duties();
        for (int i = 0; i < ds.size(); i++) {
            Domain.Duty d = ds.get(i);
            b.append(p2).append("    { \"dutyId\": ").append(q(d.dutyId()))
             .append(", \"reportTime\": ").append(q(d.reportTime().toString()))
             .append(", \"releaseTime\": ").append(q(d.releaseTime().toString()))
             .append(", \"sectors\": ").append(d.legIds().size()).append(" }")
             .append(i < ds.size() - 1 ? "," : "").append("\n");
        }
        b.append(p2).append("  ]\n").append(p2).append("}\n").append(p).append("}");
        return b.toString();
    }

    static String responseJson(Api.EvaluationResponse r, int ind) {
        String p = " ".repeat(ind), p2 = " ".repeat(ind + 2);
        StringBuilder b = new StringBuilder("{\n");
        b.append(p2).append("\"requestId\": ").append(q(r.requestId())).append(",\n");
        b.append(p2).append("\"rulesetId\": ").append(q(r.rulesetId())).append(",\n");
        b.append(p2).append("\"rulesetVersion\": ").append(q(r.rulesetVersion())).append(",\n");
        b.append(p2).append("\"rulesetSha256\": ").append(q(r.rulesetSha256())).append(",\n");
        b.append(p2).append("\"hasHardViolations\": ").append(r.hasHardViolations()).append(",\n");
        b.append(p2).append("\"violations\": [\n");
        for (int i = 0; i < r.violations().size(); i++) {
            Api.Violation v = r.violations().get(i);
            b.append(p2).append("  { \"ruleId\": ").append(q(v.ruleId()))
             .append(", \"ruleRef\": ").append(q(v.ruleRef()))
             .append(", \"scope\": ").append(q(v.scope().name()))
             .append(", \"subjectId\": ").append(q(v.subjectId()))
             .append(", \"severity\": ").append(q(v.severity().name()))
             .append(", \"actual\": ").append(v.actual())
             .append(", \"limit\": ").append(v.limit())
             .append(", \"unit\": ").append(q(v.unit()))
             .append(", \"message\": ").append(q(v.message())).append(" }")
             .append(i < r.violations().size() - 1 ? "," : "").append("\n");
        }
        b.append(p2).append("],\n").append(p2).append("\"computedValues\": [\n");
        for (int i = 0; i < r.computedValues().size(); i++) {
            Api.ComputedValue c = r.computedValues().get(i);
            b.append(p2).append("  { \"attribute\": ").append(q(c.attribute()))
             .append(", \"scope\": ").append(q(c.scope().name()))
             .append(", \"subjectId\": ").append(q(c.subjectId()))
             .append(", \"value\": ").append(c.value())
             .append(", \"unit\": ").append(q(c.unit())).append(" }")
             .append(i < r.computedValues().size() - 1 ? "," : "").append("\n");
        }
        b.append(p2).append("],\n");
        b.append(p2).append("\"stats\": { \"rulesEvaluated\": ").append(r.stats().rulesEvaluated())
         .append(", \"dutiesExamined\": ").append(r.stats().dutiesExamined())
         .append(", \"legsExamined\": ").append(r.stats().legsExamined()).append(" }\n");
        b.append(p).append("}");
        return b.toString();
    }

    static String q(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                       .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\"";
    }
}
