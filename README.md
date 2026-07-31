# FTL Engine

A flight time limitations rule engine. Rules are versioned, hash-verified data; the engine is a dependency-free Java library that drops into an existing system where an IBM ODM call currently sits.

Working name.

---

## 1. Version 1.0 scope: what "common rules globally" can actually mean

There are no common numeric rules across all airlines globally, and any product claiming otherwise is wrong in a way an airline will spot in the first meeting.

**ICAO Annex 6 sets no limits.** It obliges each Contracting State to establish flight time and duty limitations and a rest scheme for its operators, and provides for Fatigue Risk Management Systems as an alternative means of compliance. The numbers come from the State of the Operator: EASA ORO.FTL with CS-FTL.1, FAA 14 CFR Part 117, DGCA CAR Section 7 Series J Part III, CASA CAO 48.1. These differ structurally, not just numerically. On top sit operator policy and collective agreements, each of which may only be more restrictive, and the agreement is frequently the binding constraint in practice.

So the honest v1.0 is not a global rule set. It is **the universal substrate that every authority's rules compile down to**, which is a stronger asset anyway because it is what makes the multi-authority story work later.

### What is genuinely universal

**The domain model.** Crew member, duty, flight duty period, sector, pairing, roster, rest period, home base, acclimatisation state. Every authority reasons about these same objects. Getting the model right is most of version 1.0, and the one modelling error that matters is collapsing duty and FDP into a single concept: duty runs report to release, FDP runs report to the end of the final sector, and the maximum-FDP limits bite on the second.

**The rule shapes.** Every authority expresses limits in a small number of recurring forms. Eight cover everything examined so far:

| Primitive | Shape | Typical use |
|---|---|---|
| `CUMULATIVE_WINDOW` | sum of a measure over a rolling window | block time in any 28 consecutive days |
| `CUMULATIVE_CALENDAR` | sum over a calendar period | block hours in a calendar year |
| `MAX_SINGLE` | one instance against a ceiling | maximum duty period |
| `TABLE_LOOKUP` | ceiling from an n-dimensional table | max FDP by report time and sectors |
| `MIN_REST` | rest floor, optionally tied to preceding duty | minimum rest before duty |
| `COUNT_LIMIT` | count of things in a scope | max sectors per FDP |
| `SEQUENCE` | consecutive-run constraint | max consecutive duty days |
| `DERIVED_VALUE` | compute an attribute, no limit | `daily_flying_hours` |

`TABLE_LOOKUP` is the highest-value one. Authorities differ most there, amendments land there most often, and hand-written conditionals rot there fastest. Holding those tables as data means an amendment is an edit and a re-seal rather than a release.

If a real rule does not fit one of the eight, that is a signal to add a ninth primitive rather than to special-case it in the engine.

### What ships in this repo today

- the full domain model
- all eight primitives, implemented and tested
- `rules/ruleset.reference.v1.json`, one worked example of each primitive
- seal and verify tooling
- a runnable demo standing in for the ODM call site

**Every numeric limit in the reference ruleset is a demonstration value.** It implements no authority. The engine detects this and returns a warning on every response saying so. Real authority rulesets are separate files with their own provenance and a citation to the enacted provision, and they should be built one at a time, sourced, and reviewed by someone who does this for a living.

### Deliberately not built yet

Acclimatisation calculation from time zone crossings. Local time conversion, currently UTC throughout, which the FDP table lookup needs before it is real. Standby and reserve conversion to duty. Split duty and in-flight rest extensions. Commander's discretion. FRMS as an alternative means of compliance. Cabin crew differences. Each is a known gap rather than an oversight.

---

## 2. Replacing the ODM call

### The shape

```java
Ruleset rs = Ruleset.load(path, expectedSha256);   // refuses on mismatch
Api.EvaluationResponse res = new RuleEngine(rs).evaluate(
    new Api.EvaluationRequest(
        requestId, crewId, rosterId, roster,
        rulesetId, rulesetVersion,
        Map.of("daily_flying_hours", 0.0),          // custom attributes in
        Api.EvaluationRequest.Options.defaults()));

res.violations();        // scoped CREW | ROSTER | PAIRING | DUTY | LEG
res.computedValues();    // custom attributes back out
res.rulesetSha256();     // what actually produced these findings
```

Request object in, response object out, same as today. No rule server, no network hop, no new runtime, no ODM licence. One JAR with no transitive dependencies, which in an airline IT environment is a meaningfully easier conversation than adding a JSON library to the classpath.

### Run it

```bash
javac -d build/classes $(find engine/src/main/java -name "*.java")
java -cp build/classes dev.tervin.ftl.Seal  rules
java -cp build/classes dev.tervin.ftl.Seal  rules --check
java -cp build/classes dev.tervin.ftl.Demo  rules/ruleset.reference.v1.json
```

The demo builds a roster that breaches five rules across three scopes and prints the response.

### Why this beats ODM on one axis, and only one

Be precise about the claim, because overclaiming here is how a technically sound product loses a deal to a risk-averse buyer.

ODM is mature, heavily hardened, and has a Rete implementation you are not going to beat on large rule sets. It has business-user rule authoring, which this does not. Do not argue those points.

**The axis where this genuinely wins is auditability.** ODM versions by deployment artefact. When an airline is asked which rule produced a rostering decision eighteen months ago, reconstructing it means reconstructing a RuleApp deployment, and once that artefact has been replaced the answer is often unavailable in practice. This engine is content-addressed: the response carries the SHA-256 of the exact ruleset bytes evaluated. Archive the ruleset alongside the decision and the evaluation is reproducible years later, byte for byte. The engine refuses outright to evaluate against a file that does not match its seal, so an unverified rule set cannot silently produce decisions.

That single property is what an auditor, a regulator, a union grievance, or a court actually asks for, and it is the thing to lead with.

Secondary advantages, worth mentioning but not worth leading with: no ODM licence cost, rules diff in an ordinary pull request, a specialist can review the tables without reading Java, and no vendor lock-in.

### How to actually displace an incumbent

Do not sell "replace your rule engine". Nobody bets an operation on that, and they are right not to.

Sell **shadow mode**. Run this alongside ODM on the same inputs, diff the outputs, and report the differences. That is a low-risk engagement that pays for itself immediately, because the diffs are interesting whichever way they fall: where the engines agree you have built confidence, and where they disagree you have found either a bug in your implementation or, more often, an undocumented behaviour in theirs that nobody currently knows about.

Ship a `ShadowComparator` that takes both responses and produces a reconciliation report. Sequenced properly:

1. shadow mode, read-only, no decisions taken from this engine
2. equivalence established on a defined rule subset, evidenced by the diff report
3. this engine becomes authoritative for that subset, ODM retained for the rest
4. subset expands

By stage 3 the audit story is the reason they keep going, not the licence saving.

---

## The demo

Live at GitHub Pages once deployed. Four panels:

1. **Violations** — a roster you can change with sliders, evaluated live in the browser, findings grouped by scope with severity and citation.
2. **Java integration** — the call site, and the real serialised request and response objects.
3. **Audit** — the hash chain, and a tamper button that raises one FDP table cell and shows the engine refusing to run.
4. **Conformance** — the browser evaluator diffed against the Java output, in your browser, on every load.

### Why there are two engines

GitHub Pages cannot run a JVM, and a demo that only replays canned output is not a demo of a rule engine. So `web/engine.js` is a second implementation of the same eight primitives.

Two implementations of one specification drift unless something stops them. `web/fixtures.json` holds authoritative Java output for five scenarios; the browser reproduces it on every page load, and `tools/conformance.mjs` fails the build on any difference. CI also regenerates the fixtures and fails if the committed ones were stale, so the Java engine cannot change without the fixtures following.

This turns the demo's biggest weakness into its strongest argument. **It is the shadow comparator, run on the product itself** — which is exactly what an airline does when running this alongside ODM.

```bash
javac -d build/classes $(find engine/src/main/java -name "*.java")
java -cp build/classes dev.tervin.ftl.Seal      rules
java -cp build/classes dev.tervin.ftl.Fixtures  rules/ruleset.reference.v1.json web/fixtures.json
node tools/conformance.mjs
python3 -m http.server 8000     # then open /web/
```

## Repository layout

```
rules/
  ruleset.reference.v1.json   the primitives, with demonstration values
  registry.json               generated: hash of every ruleset
engine/src/main/java/dev/tervin/ftl/
  model/Domain.java           crew, leg, duty, pairing, roster, rest
  api/Api.java                request, response, violation, computed value
  eval/Json.java              minimal parser, so there are no dependencies
  eval/Ruleset.java           load and hash-verify
  eval/RuleEngine.java        the eight primitives
  Demo.java                   stands in for the ODM call site
  Seal.java                   seal and verify CLI
  Fixtures.java               emits authoritative output for the browser to match
web/
  index.html                  the demo
  engine.js                   browser port of the eight primitives
  fixtures.json               generated: authoritative Java output
tools/
  conformance.mjs             diffs the two engines, fails the build on drift
.github/workflows/deploy.yml  verify, then deploy to Pages
```

## Next three things

1. **Local time and acclimatisation.** The FDP table lookup is keyed on report local hour and currently uses UTC. Until that is right the table primitive is structurally correct but operationally wrong, and it is the most consequential gap in the engine.
2. **One real authority ruleset**, sourced and cited, most sensibly DGCA CAR Section 7 Series J Part III given where you are and who you know. One authority done properly is worth more than four done approximately.
3. **The shadow comparator**, because it is the thing that gets this into a customer without anyone taking a risk.
