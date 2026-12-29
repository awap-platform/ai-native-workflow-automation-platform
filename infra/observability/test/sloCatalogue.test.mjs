// SLO catalogue and recording-rule validation tests (issue #659).
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { metricBase, metricTokens } from "../../grafana/lib/metrics.mjs";
import {
  renderSloTable,
  validateCommittedSloCatalogue,
  validateSloCatalogue,
} from "../lib/slo-catalogue.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../../..");
const read = (relative) => readFileSync(join(ROOT, relative), "utf8");
const catalogueText = read("infra/observability/slo.json");
const metricCatalog = JSON.parse(read("infra/grafana/metric-catalog.json"));
const alertSource = [
  "infra/prometheus/alert-rules.yml",
  "infra/prometheus/rum-alert-rules.yml",
  "infra/prometheus/cdc-alert-rules.yml",
]
  .map((file) => read(file))
  .join("\n");
const runbookText = read("docs/operations-runbook.md");

function catalogue(overrides = {}) {
  return { ...JSON.parse(catalogueText), ...overrides };
}

function validate(candidate) {
  return validateSloCatalogue(candidate, { metricCatalog, alertSource, runbookText, root: ROOT });
}

test("sloCatalogue.test.mjs validates the catalogue schema and every referenced metric exists in the catalog", () => {
  const result = validateCommittedSloCatalogue();
  assert.deepEqual(result.violations, []);
  assert.ok(result.catalogue.services.length >= 6);
  assert.equal(result.catalogue.schema, 1);
  const cli = spawnSync(process.execPath, ["infra/observability/validate-slo-catalogue.mjs"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(cli.status, 0, cli.stderr);
  assert.match(cli.stdout, /SLO\(s\) and \d+ alert map entries validated/);
});

test("sloCatalogue.test.mjs confirms every SLO has an owner, objective, window and runbook link", () => {
  const { services } = catalogue();
  for (const service of services) {
    assert.ok(service.owner);
    assert.ok(service.objective?.target > 0 && service.objective?.target <= 100);
    assert.match(service.window, /^[1-9]\d*[mhd]$/);
    assert.match(service.runbook_url, /^docs\/operations-runbook\.md#/);
    assert.ok(service.rationale.length > 10);
    assert.ok(service.alerts.length > 0, `${service.id} must map at least one alert`);
  }
  assert.equal(validate(catalogue()).length, 0);
});

test("sloCatalogue.test.mjs fails when a metric is absent from the catalog", () => {
  const broken = catalogue();
  broken.services[0].sli.metric = "awap_missing_sli_metric";
  const violations = validate(broken).join("\n");
  assert.match(violations, /sli metric awap_missing_sli_metric is not in the metric catalog/);
  const brokenRecording = catalogue();
  brokenRecording.recording_rules = [...brokenRecording.recording_rules, "awap:slo:missing:5m"];
  assert.match(validate(brokenRecording).join("\n"), /recording rule awap:slo:missing:5m is not defined/);
});

test("sloCatalogue.test.mjs fails on an invalid objective above 100 percent or zero window", () => {
  const high = catalogue();
  high.services[0].objective = { target: 101, unit: "percent", comparator: ">=" };
  assert.match(validate(high).join("\n"), /objective target must be in \(0, 100\] percent/);
  const zero = catalogue();
  zero.services[0].objective = { target: 0, unit: "percent", comparator: ">=" };
  assert.match(validate(zero).join("\n"), /objective target must be in \(0, 100\] percent/);
  const badUnit = catalogue();
  badUnit.services[0].objective = { target: 99, unit: "ms", comparator: ">=" };
  assert.match(validate(badUnit).join("\n"), /objective unit must be percent/);
  const zeroWindow = catalogue();
  zeroWindow.services[0].window = "0d";
  assert.match(validate(zeroWindow).join("\n"), /window must be a positive duration/);
  const badWindow = catalogue();
  badWindow.services[0].window = "-3d";
  assert.match(validate(badWindow).join("\n"), /window must be a positive duration/);
});

test("sloCatalogue.test.mjs fails on missing rationale, owner, runbook or dead runbook anchor", () => {
  const noRationale = catalogue();
  noRationale.services[0].rationale = " ";
  assert.match(validate(noRationale).join("\n"), /rationale is required/);
  const noOwner = catalogue();
  noOwner.services[0].owner = "";
  assert.match(validate(noOwner).join("\n"), /owner is required/);
  const noRunbook = catalogue();
  noRunbook.services[0].runbook_url = "docs/operations-runbook.md#not-a-real-heading";
  assert.match(validate(noRunbook).join("\n"), /runbook anchor does not exist/);
  const deadFile = catalogue();
  deadFile.services[0].runbook_url = "docs/nope.md#missing";
  assert.match(validate(deadFile).join("\n"), /runbook file does not exist/);
  const noPolicy = catalogue();
  noPolicy.error_budget_policy = { freeze_on_exhausted: false, rollback_on_fast_burn: true };
  assert.match(validate(noPolicy).join("\n"), /error_budget_policy must freeze releases/);
  const duplicateId = catalogue();
  duplicateId.services[1].id = duplicateId.services[0].id;
  assert.match(validate(duplicateId).join("\n"), /duplicate SLO id/);
});

test("sloCatalogue.test.mjs fails when two SLOs reference the same owner-less alert and when an alert is orphaned", () => {
  const shared = catalogue();
  const second = shared.services[1];
  const sharedAlert = shared.services[0].alerts[0];
  second.alerts = [...second.alerts, sharedAlert];
  delete second.owner;
  const violations = validate(shared).join("\n");
  assert.match(violations, /duplicate alert without a single owner/);
  assert.match(violations, /owner is required/);

  const orphan = catalogue();
  const alertName = Object.keys(orphan.alert_map)[0];
  delete orphan.alert_map[alertName];
  assert.match(validate(orphan).join("\n"), /is an orphan: no alert_map entry/);
  const unknownAlert = catalogue();
  unknownAlert.alert_map["AwapDoesNotExist"] = "backend_http_availability";
  assert.match(validate(unknownAlert).join("\n"), /references unknown alert AwapDoesNotExist/);
  const unknownSlo = catalogue();
  unknownSlo.alert_map[alertName] = "no-such-slo";
  assert.match(validate(unknownSlo).join("\n"), /unknown SLO no-such-slo/);
  const mismatch = catalogue();
  const mapped = Object.keys(mismatch.alert_map)[1];
  const current = mismatch.alert_map[mapped];
  const other = mismatch.services.find((service) => service.id !== current).id;
  mismatch.alert_map[mapped] = other;
  assert.match(validate(mismatch).join("\n"), /but the SLO alert list assigns it to/);

  for (const broken of [null, [], { schema: 2 }, { schema: 1, services: [] }]) {
    assert.ok(validate(broken).length > 0);
  }
});

test("sloCatalogue.test.mjs keeps the rendered SLO table in sync and every recording-rule expression catalogued", () => {
  const committed = read("docs/slo-catalogue.md");
  assert.equal(committed, renderSloTable(catalogue()));
  const catalog = new Set(metricCatalog.metrics.map((entry) => metricBase(entry.name)));
  const missing = [];
  const blocks = alertSource.split(/\n(?=\s*- record: )/).filter((block) => block.includes("- record:"));
  for (const block of blocks) {
    const name = block.match(/- record: (\S+)/)[1];
    const expr = block.split("expr:")[1]?.split(/\n\s*- record:|$/)[0] ?? "";
    for (const token of metricTokens(expr)) {
      if (!catalog.has(metricBase(token))) {
        missing.push(`${name}: ${token}`);
      }
    }
  }
  assert.deepEqual(missing, [], `uncatalogued recording-rule metrics: ${missing.join(", ")}`);
});

test("sloCatalogue.test.mjs rejects malformed catalogue inputs through the loader", () => {
  assert.throws(
    () => validateCommittedSloCatalogue({ root: ROOT, cataloguePath: "missing.json" }),
    /cannot read/,
  );
  const dir = `${ROOT}/infra/observability`;
  assert.throws(
    () => validateCommittedSloCatalogue({ root: dir, cataloguePath: "slo.json" }),
    /cannot read/,
  );
});
