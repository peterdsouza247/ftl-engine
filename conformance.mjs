#!/usr/bin/env node
/**
 * conformance.mjs — hold the two engines to each other.
 *
 *   node tools/conformance.mjs
 *
 * Runs every fixture scenario through the JavaScript evaluator and diffs the
 * result against the Java output committed in web/fixtures.json. Any difference
 * fails the build.
 *
 * This is the shadow comparator in miniature. The same code shape compares this
 * engine against ODM during a migration: same inputs, two engines, diff the
 * findings, and treat a difference as a defect in one of them rather than as
 * noise to be reconciled by hand.
 */

import { readFile } from 'node:fs/promises';
import { evaluate, buildRoster } from '../web/engine.js';

const ruleset = JSON.parse(await readFile('rules/ruleset.reference.v1.json', 'utf8'));
const fixtures = JSON.parse(await readFile('web/fixtures.json', 'utf8'));

// The browser evaluator uses performance.now(); Node has it globally from 16.
const key = (v) => `${v.ruleId}|${v.scope}|${v.subjectId}|${v.severity}|${v.actual}|${v.limit}|${v.message}`;
const ckey = (c) => `${c.attribute}|${c.scope}|${c.subjectId}|${c.value}|${c.unit}`;

let failures = 0;
let compared = 0;

console.log(`ruleset ${fixtures.ruleset.id} v${fixtures.ruleset.version}  ${fixtures.ruleset.sha256.slice(0, 12)}\u2026\n`);

for (const sc of fixtures.scenarios) {
  const roster = buildRoster(sc.params);
  const js = evaluate(ruleset, roster);
  const java = sc.response;

  const errs = [];

  if (js.violations.length !== java.violations.length) {
    errs.push(`violation count: java ${java.violations.length}, js ${js.violations.length}`);
  }
  if (js.computedValues.length !== java.computedValues.length) {
    errs.push(`computed count: java ${java.computedValues.length}, js ${js.computedValues.length}`);
  }
  if (js.hasHardViolations !== java.hasHardViolations) {
    errs.push(`hasHardViolations: java ${java.hasHardViolations}, js ${js.hasHardViolations}`);
  }

  const javaV = new Set(java.violations.map(key));
  const jsV = new Set(js.violations.map(key));
  for (const k of javaV) if (!jsV.has(k)) errs.push(`only in java: ${k}`);
  for (const k of jsV) if (!javaV.has(k)) errs.push(`only in js:   ${k}`);

  const javaC = new Set(java.computedValues.map(ckey));
  const jsC = new Set(js.computedValues.map(ckey));
  for (const k of javaC) if (!jsC.has(k)) errs.push(`computed only in java: ${k}`);
  for (const k of jsC) if (!javaC.has(k)) errs.push(`computed only in js:   ${k}`);

  if (js.stats.dutiesExamined !== java.stats.dutiesExamined) {
    errs.push(`duties: java ${java.stats.dutiesExamined}, js ${js.stats.dutiesExamined}`);
  }
  if (js.stats.legsExamined !== java.stats.legsExamined) {
    errs.push(`legs: java ${java.stats.legsExamined}, js ${js.stats.legsExamined}`);
  }

  compared += java.violations.length + java.computedValues.length;

  if (errs.length) {
    failures += errs.length;
    console.error(`FAIL  ${sc.id.padEnd(12)} ${sc.title}`);
    errs.forEach((e) => console.error(`        ${e}`));
  } else {
    console.log(`ok    ${sc.id.padEnd(12)} ${String(java.violations.length).padStart(2)} violations, `
      + `${String(java.computedValues.length).padStart(2)} computed values`);
  }
}

console.log(`\n${fixtures.scenarios.length} scenarios, ${compared} findings compared, ${failures} difference(s)`);
if (failures) {
  console.error('\nThe browser evaluator and the Java engine disagree. One of them is wrong.');
  console.error('Do not deploy the demo until they agree: it exists to show that they do.');
  process.exit(1);
}
console.log('Engines agree.');
