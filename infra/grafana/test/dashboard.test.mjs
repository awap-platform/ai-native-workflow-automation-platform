import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { test } from "node:test";
import { validateDashboard, runbookSloPanels } from "../lib/dashboard.mjs";
import { metricBase, metricTokens } from "../lib/metrics.mjs";

const DASHBOARD = new URL("../provisioning/dashboards/awap.json", import.meta.url);
const PROVIDER = new URL("../provisioning/dashboards/dashboards.yml", import.meta.url);
const DATASOURCE = new URL("../provisioning/datasources/datasource.yml", import.meta.url);
const CATALOG = new URL("../metric-catalog.json", import.meta.url);
const SLO_CATALOGUE = new URL("../../observability/slo.json", import.meta.url);
const RUNBOOK = new URL("../../../docs/operations-runbook.md", import.meta.url);
const EXPECTATIONS = new URL("../query-expectations.json", import.meta.url);
const SLO_PANELS = [
  ["SLO: backend HTTP availability ratio", "awap:slo:backend_http_availability:ratio"],
  ["SLO: backend HTTP availability remaining error budget", "awap:slo:backend_http_error_budget_remaining:ratio"],
  ["SLO: backend HTTP availability burn rate short window (5m)", "awap:slo:backend_http_burn_rate:5m"],
  ["SLO: backend HTTP availability burn rate long window (1h)", "awap:slo:backend_http_burn_rate:1h"],
  ["SLO: backend HTTP latency p95 per service", "awap:slo:backend_http_latency_p95:5m"],
];

async function loadJson(url) {
  return JSON.parse(await readFile(url, "utf8"));
}

test("dashboard JSON parses and has unique panel ids", async () => {
  const dashboard = await loadJson(DASHBOARD);
  assert.equal(dashboard.uid, "awap-overview");
  assert.ok(Array.isArray(dashboard.panels) && dashboard.panels.length >= 9);
  const ids = dashboard.panels.map((panel) => panel.id);
  assert.equal(new Set(ids).size, ids.length, "panel ids must be unique");
});

test("dashboard covers every required panel from the issue", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const titles = dashboard.panels.map((panel) => panel.title);
  for (const expected of [
    "Workflow success vs failure rate",
    "Workflow failure ratio",
    "Task completion rate",
    "Task decisions",
    "Workflow process duration p95",
    "Notification deliveries and failures",
    "Notification retry lag and dispatch latency",
    "Outbox backlog, relay rate and DLQ",
  ]) {
    assert.ok(titles.includes(expected), `missing panel: ${expected}`);
  }
});

test("tenant and channel template variables filter the panels", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const variables = dashboard.templating.list.map((variable) => variable.name);
  assert.deepEqual(variables, ["tenant", "channel"]);
  for (const variable of dashboard.templating.list) {
    assert.equal(variable.includeAll, true);
    assert.equal(variable.type, "query");
    assert.ok(variable.query.query.startsWith("label_values("));
  }
  const filtered = dashboard.panels.flatMap((panel) => panel.targets).filter((target) =>
    String(target.expr).includes("$tenant") || String(target.expr).includes("$channel"),
  );
  assert.ok(filtered.length >= 6, "most panels must honour the tenant/channel variables");
});

test("every panel query references a catalogued metric", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const catalog = new Set(
    (await loadJson(CATALOG)).metrics.map((entry) => metricBase(entry.name)),
  );
  const missing = [];
  for (const panel of dashboard.panels) {
    assert.ok(Array.isArray(panel.targets) && panel.targets.length > 0, `${panel.title} has no query`);
    for (const target of panel.targets) {
      assert.ok(String(target.expr).trim().length > 0);
      for (const token of metricTokens(target.expr)) {
        if (!catalog.has(metricBase(token))) {
          missing.push(`${panel.title}: ${token}`);
        }
      }
    }
  }
  assert.deepEqual(missing, [], `uncatalogued metrics: ${missing.join(", ")}`);
});

test("backend panels pin the awap-backend scrape job (issue #409)", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const expressions = dashboard.panels
    .flatMap((panel) => panel.targets)
    .map((target) => String(target.expr));
  const backend = expressions.filter(
    (expression) =>
      /awap_(?!rum_)/.test(expression) || expression.includes("http_server_requests"),
  );
  assert.ok(backend.length > 0, "the dashboard must query backend metrics");
  const missing = backend.filter(
    (expression) => !expression.includes('job="awap-backend"'),
  );
  assert.deepEqual(missing, [], `panels without the scrape job filter: ${missing.join(" | ")}`);
});

test("every panel uses the provisioned Prometheus datasource", async () => {
  const dashboard = await loadJson(DASHBOARD);
  for (const panel of dashboard.panels) {
    assert.deepEqual(panel.datasource, { type: "prometheus", uid: "prometheus" });
  }
  assert.ok(dashboard.links.some((link) => link.url.includes("operations-runbook.md")));
});

test("the provisioned datasource actually has the UID the panels reference", async () => {
  const datasource = await readFile(DATASOURCE, "utf8");
  assert.match(datasource, /^\s*uid: prometheus$/m, "datasource UID must be pinned to prometheus");
  assert.match(datasource, /url: http:\/\/prometheus:9090/);
});

test("the dashboard file provider is provisioned and points at the mounted JSON", async () => {
  const provider = await readFile(PROVIDER, "utf8");
  assert.match(provider, /^apiVersion: 1$/m);
  assert.match(provider, /type: file/);
  assert.match(provider, /path: \/etc\/grafana\/provisioning\/dashboards/);
});

test("the SLA breach panel queries the detector counter with the scrape job and tenant filter", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const panel = dashboard.panels.find((entry) => entry.title === "SLA breaches (1h)");
  assert.ok(panel, "missing SLA breaches panel");
  const expressions = panel.targets.map((target) => String(target.expr));
  assert.ok(
    expressions.some(
      (expr) =>
        expr.includes("awap_sla_breaches_total") &&
        expr.includes('job="awap-backend"') &&
        expr.includes('tenant=~"$tenant"'),
    ),
    `SLA breach panel must filter the detector counter by scrape job and tenant: ${expressions.join(" | ")}`,
  );
});


async function validationContext() {
  return {
    metricCatalog: await loadJson(CATALOG),
    sloCatalogue: await loadJson(SLO_CATALOGUE),
  };
}

test("dashboard validation accepts the committed dashboard and links every SLO panel", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const violations = validateDashboard(dashboard, await validationContext());
  assert.deepEqual(violations, []);
  const sloPanels = dashboard.panels.filter((panel) => panel.title.startsWith("SLO:"));
  assert.equal(sloPanels.length, SLO_PANELS.length);
  for (const [title, expr] of SLO_PANELS) {
    const panel = dashboard.panels.find((entry) => entry.title === title);
    assert.ok(panel, `missing SLO panel ${title}`);
    assert.ok(panel.sloId, `${title} must link to the SLO catalogue`);
    assert.ok(panel.targets.some((target) => target.expr.includes(expr)), `${title} query`);
  }
});

test("dashboard validation fails on a duplicate panel id or duplicate title", async () => {
  const context = await validationContext();
  const duplicateId = await loadJson(DASHBOARD);
  duplicateId.panels[1].id = duplicateId.panels[0].id;
  assert.match(validateDashboard(duplicateId, context).join("\n"), /duplicate panel id/);
  const duplicateTitle = await loadJson(DASHBOARD);
  duplicateTitle.panels[1].title = duplicateTitle.panels[0].title;
  assert.match(validateDashboard(duplicateTitle, context).join("\n"), /duplicate panel title/);
});

test("dashboard validation fails when an SLO panel title does not match the SLO catalogue key", async () => {
  const context = await validationContext();
  const wrongTitle = await loadJson(DASHBOARD);
  const panel = wrongTitle.panels.find((entry) => entry.title === SLO_PANELS[0][0]);
  panel.title = "SLO: made up availability panel";
  assert.match(
    validateDashboard(wrongTitle, context).join("\n"),
    /SLO panel title does not match catalogue title/,
  );
  const unknownSlo = await loadJson(DASHBOARD);
  const linked = unknownSlo.panels.find((entry) => entry.title === SLO_PANELS[0][0]);
  linked.sloId = "not_a_catalogue_slo";
  assert.match(validateDashboard(unknownSlo, context).join("\n"), /unknown SLO id/);
  const unlinked = await loadJson(DASHBOARD);
  const bare = unlinked.panels.find((entry) => entry.title === SLO_PANELS[0][0]);
  delete bare.sloId;
  assert.match(validateDashboard(unlinked, context).join("\n"), /SLO panel has no sloId/);
  const missingRule = await loadJson(DASHBOARD);
  const rulePanel = missingRule.panels.find((entry) => entry.title === SLO_PANELS[0][0]);
  rulePanel.targets[0].expr = "awap:slo:not_a_recording_rule:5m";
  assert.match(validateDashboard(missingRule, context).join("\n"), /unknown SLO recording rule/);
});

test("dashboard validation rejects an uncatalogued metric and an empty target", async () => {
  const context = await validationContext();
  const unknownMetric = await loadJson(DASHBOARD);
  unknownMetric.panels[0].targets[0].expr = "rate(awap_missing_metric_total[5m])";
  assert.match(validateDashboard(unknownMetric, context).join("\n"), /uncatalogued metric/);
  const noTargets = await loadJson(DASHBOARD);
  noTargets.panels[0].targets = [];
  assert.match(validateDashboard(noTargets, context).join("\n"), /panel has no targets/);
  const emptyExpr = await loadJson(DASHBOARD);
  emptyExpr.panels[0].targets[0].expr = "   ";
  assert.match(validateDashboard(emptyExpr, context).join("\n"), /empty query target/);
  assert.ok(validateDashboard(null, context).length > 0);
});

test("query expectations declare every SLO panel and the runbook lists the same panels", async () => {
  const dashboard = await loadJson(DASHBOARD);
  const expectations = await loadJson(EXPECTATIONS);
  const sloTitles = dashboard.panels
    .filter((panel) => panel.title.startsWith("SLO:"))
    .map((panel) => panel.title);
  for (const title of sloTitles) {
    assert.equal(expectations.panels[title], "series", `${title} needs a query expectation`);
  }
  const runbook = await readFile(RUNBOOK, "utf8");
  const listed = runbookSloPanels(runbook);
  assert.ok(listed.length > 0, "runbook O3 must list the SLO panels");
  assert.deepEqual([...listed].sort(), [...sloTitles].sort());
});
