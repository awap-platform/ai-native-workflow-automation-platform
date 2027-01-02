import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

/**
 * Rule test coverage guard (issue 741).
 *
 * Every alert and recording rule in a Prometheus rule file must have at least one entry in the
 * matching promtool unit test file, so a new rule cannot ship without a firing or non-firing test.
 * The same guard keeps the CI step that runs each promtool suite wired.
 */

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../../..");
const read = (relative) => readFileSync(join(ROOT, relative), "utf8");

/** Rule files and the promtool suite that must exercise them. */
const RULE_SUITES = [
  {
    ruleFile: "infra/prometheus/alert-rules.yml",
    testFile: "infra/prometheus/test/alert-rules.test.yml",
  },
  {
    ruleFile: "infra/prometheus/cdc-alert-rules.yml",
    testFile: "infra/prometheus/test/cdc-alert-rules.test.yml",
  },
  {
    ruleFile: "infra/prometheus/rum-alert-rules.yml",
    testFile: "infra/prometheus/test/rum-alert-rules.test.yml",
  },
  {
    ruleFile: "infra/observability/alerts/auth-session.rules.yml",
    testFile: "infra/observability/alerts/auth-session.rules.test.yml",
  },
  {
    ruleFile: "infra/observability/alerts/tenant-signup.rules.yml",
    testFile: "infra/observability/alerts/tenant-signup.rules.test.yml",
  },
];

/** Returns every `alert` and `record` name declared in a rule file. */
export function declaredRules(yaml) {
  return [...yaml.matchAll(/^\s*-\s*(alert|record):\s*(\S+)/gm)].map((match) => ({
    kind: match[1],
    name: match[2],
  }));
}

/** Returns the rule names a promtool test file exercises, split by rule kind. */
export function testedRules(yaml) {
  const alerts = new Set(
    [...yaml.matchAll(/^\s*(?:-\s*)?alertname:\s*(\S+)/gm)].map((match) => match[1]),
  );
  const records = new Set(
    [...yaml.matchAll(/^\s*-\s*expr:\s*(\S+)\s*$/gm)].map((match) => match[1]),
  );
  return { alerts, records };
}

/** Lists the declared rules that have no entry in the promtool suite. */
export function missingRuleCoverage(ruleYaml, testYaml) {
  const tested = testedRules(testYaml);
  return declaredRules(ruleYaml)
    .filter((rule) => !(rule.kind === "alert" ? tested.alerts : tested.records).has(rule.name))
    .map((rule) => `${rule.kind} ${rule.name}`);
}

test("every alert and recording rule has at least one promtool test entry", () => {
  for (const suite of RULE_SUITES) {
    const missing = missingRuleCoverage(read(suite.ruleFile), read(suite.testFile));
    assert.deepEqual(missing, [], `${suite.ruleFile} lacks promtool coverage: ${missing.join(", ")}`);
  }
});

test("the coverage check fails when a rule is added without a promtool entry", () => {
  const ruleYaml = `
groups:
  - name: sample
    rules:
      - alert: SampleAlert
        expr: up == 0
      - record: sample:ratio
        expr: 1
`;
  const partial = "tests:\n  - alert_rule_test:\n      - alertname: SampleAlert\n";
  assert.deepEqual(missingRuleCoverage(ruleYaml, partial), ["record sample:ratio"]);
  const empty = "tests: []\n";
  assert.deepEqual(missingRuleCoverage(ruleYaml, empty), [
    "alert SampleAlert",
    "record sample:ratio",
  ]);
  const complete = `${partial}    promql_expr_test:\n      - expr: sample:ratio\n`;
  assert.deepEqual(missingRuleCoverage(ruleYaml, complete), []);
});

test("CI runs each promtool rule test suite", () => {
  const ci = read(".github/workflows/ci.yml");
  // The prometheus suites are passed by file name; the observability alert suites run through the
  // `for rules in auth-session tenant-signup` loop and are matched by their rules prefix.
  const markers = [
    "alert-rules.test.yml",
    "cdc-alert-rules.test.yml",
    "rum-alert-rules.test.yml",
    "auth-session",
    "tenant-signup",
  ];
  for (const marker of markers) {
    assert.ok(ci.includes(marker), `ci.yml must run ${marker}`);
  }
});
