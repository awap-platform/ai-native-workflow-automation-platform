// SLO catalogue validation (issue #659).
//
// Validates the per-service SLO catalogue against the repository metric catalog and the real
// Prometheus rule file: required fields, objective and window bounds, rationale, resolving
// runbook anchors, catalogued SLI metrics, existing recording rules and alerts, one owner per
// alert and no orphan alerts.

import { existsSync, readFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const DEFAULT_CATALOGUE = "infra/observability/slo.json";
export const METRIC_CATALOG = "infra/grafana/metric-catalog.json";
export const ALERT_RULES = [
  "infra/prometheus/alert-rules.yml",
  "infra/prometheus/rum-alert-rules.yml",
  "infra/prometheus/cdc-alert-rules.yml",
];
export const RUNBOOK = "docs/operations-runbook.md";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../../..");

function metricBase(name) {
  return String(name).replace(/_(bucket|total|count|sum)$/, "");
}

function isBlank(value) {
  return typeof value !== "string" || value.trim() === "";
}

/** Minimal GitHub-style heading slug used by the repository runbooks. */
export function headingSlug(text) {
  return String(text)
    .trim()
    .toLowerCase()
    .replace(/[^\p{L}\p{N}\s-]/gu, "")
    .replace(/\s/g, "-");
}

export function runbookAnchors(markdown) {
  return new Set(
    String(markdown ?? "")
      .split(/\r?\n/)
      .filter((line) => /^#{1,6}\s+/.test(line))
      .map((line) => headingSlug(line.replace(/^#{1,6}\s+/, ""))),
  );
}

export function alertNames(alertSource) {
  return [...String(alertSource).matchAll(/^\s*- alert: (\S+)$/gm)].map((match) => match[1]);
}

export function recordNames(alertSource) {
  return [...String(alertSource).matchAll(/^\s*- record: (\S+)$/gm)].map((match) => match[1]);
}

export function validateSloCatalogue(
  catalogue,
  {
    metricCatalog,
    alertSource,
    runbookText = readFileSync(join(ROOT, RUNBOOK), "utf8"),
    exists,
    root = ROOT,
  } = {},
) {
  const existsAt = exists ?? ((path) => existsSync(join(root, path)));
  const violations = [];
  if (!catalogue || typeof catalogue !== "object" || Array.isArray(catalogue)) {
    return ["slo catalogue must be a JSON object"];
  }
  if (catalogue.schema !== 1) {
    violations.push("slo catalogue schema must be 1");
  }
  if (isBlank(catalogue.owner)) {
    violations.push("slo catalogue owner is required");
  }
  if (isBlank(catalogue.review_cadence)) {
    violations.push("slo catalogue review_cadence is required");
  }
  const policy = catalogue.error_budget_policy;
  if (!policy || policy.freeze_on_exhausted !== true || policy.rollback_on_fast_burn !== true) {
    violations.push("error_budget_policy must freeze releases and roll back on exhausted budget");
  }
  if (!Array.isArray(catalogue.services) || catalogue.services.length === 0) {
    return [...violations, "slo catalogue services list is missing or empty"];
  }
  const metrics = new Set(
    (metricCatalog?.metrics ?? []).map((entry) => metricBase(entry.name)),
  );
  const alerts = new Set(alertNames(alertSource ?? ""));
  const records = new Set(recordNames(alertSource ?? ""));
  const anchors = runbookAnchors(runbookText);
  const ids = new Set();
  const alertOwners = new Map();

  for (const service of catalogue.services) {
    const id = service?.id ?? "(missing id)";
    if (isBlank(service?.id)) {
      violations.push("every SLO needs an id");
    } else if (ids.has(service.id)) {
      violations.push(`duplicate SLO id ${service.id}`);
    }
    ids.add(service?.id);
    for (const field of ["service", "owner", "description", "rationale", "window", "runbook_url"]) {
      if (isBlank(service?.[field])) {
        violations.push(`${id}: ${field} is required`);
      }
    }
    const objective = service?.objective;
    if (!objective || typeof objective !== "object") {
      violations.push(`${id}: objective is required`);
    } else {
      const target = Number(objective.target);
      if (!Number.isFinite(target) || target <= 0 || target > 100) {
        violations.push(`${id}: objective target must be in (0, 100] percent`);
      }
      if (objective.unit !== "percent") {
        violations.push(`${id}: objective unit must be percent`);
      }
    }
    if (!isBlank(service?.window) && !/^[1-9]\d*[mhd]$/.test(service.window)) {
      violations.push(`${id}: window must be a positive duration like 30d`);
    }
    const sli = service?.sli;
    if (!sli || typeof sli !== "object") {
      violations.push(`${id}: sli is required`);
    } else {
      if (isBlank(sli.type)) {
        violations.push(`${id}: sli.type is required`);
      }
      if (isBlank(sli.metric)) {
        violations.push(`${id}: sli.metric is required`);
      } else if (!metrics.has(metricBase(sli.metric))) {
        violations.push(`${id}: sli metric ${sli.metric} is not in the metric catalog`);
      }
      if (sli.threshold_ms !== undefined && !(Number(sli.threshold_ms) > 0)) {
        violations.push(`${id}: sli.threshold_ms must be positive`);
      }
    }
    if (!isBlank(service?.runbook_url)) {
      const [file, anchor] = String(service.runbook_url).split("#");
      if (!file || !existsAt(file)) {
        violations.push(`${id}: runbook file does not exist: ${file}`);
      } else if (!anchor || !anchors.has(anchor)) {
        violations.push(`${id}: runbook anchor does not exist: ${service.runbook_url}`);
      }
    }
    const rules = service?.recording_rules ?? [];
    if (!Array.isArray(rules)) {
      violations.push(`${id}: recording_rules must be a list`);
    } else {
      for (const rule of rules) {
        if (!records.has(rule)) {
          violations.push(`${id}: recording rule ${rule} is not defined in alert-rules.yml`);
        }
      }
    }
    const serviceAlerts = service?.alerts;
    if (!Array.isArray(serviceAlerts)) {
      violations.push(`${id}: alerts must be a list`);
      continue;
    }
    for (const alert of serviceAlerts) {
      if (!alerts.has(alert)) {
        violations.push(`${id}: alert ${alert} is not defined in alert-rules.yml`);
      }
      if (alertOwners.has(alert) && alertOwners.get(alert) !== id) {
        violations.push(
          `${id}: alert ${alert} is already referenced by SLO ${alertOwners.get(alert)} (duplicate alert without a single owner)`,
        );
      }
      alertOwners.set(alert, id);
    }
  }

  const alertMap = catalogue.alert_map;
  if (!alertMap || typeof alertMap !== "object" || Array.isArray(alertMap)) {
    violations.push("alert_map is required and must map every alert to an SLO");
  } else {
    for (const alert of alerts) {
      if (!(alert in alertMap)) {
        violations.push(`alert ${alert} is an orphan: no alert_map entry`);
      }
    }
    for (const [alert, slo] of Object.entries(alertMap)) {
      if (!alerts.has(alert)) {
        violations.push(`alert_map references unknown alert ${alert}`);
      }
      if (!ids.has(slo)) {
        violations.push(`alert_map maps ${alert} to unknown SLO ${slo}`);
      } else if (alertOwners.has(alert) && alertOwners.get(alert) !== slo) {
        violations.push(
          `alert_map maps ${alert} to ${slo} but the SLO alert list assigns it to ${alertOwners.get(alert)}`,
        );
      }
    }
  }
  if (Array.isArray(catalogue.recording_rules)) {
    for (const rule of catalogue.recording_rules) {
      if (!records.has(rule)) {
        violations.push(`catalogue recording rule ${rule} is not defined in alert-rules.yml`);
      }
    }
  }
  return violations;
}

/** Renders the Markdown SLO table committed in docs/slo-catalogue.md (issue #659). */
export function renderSloTable(catalogue) {
  const lines = [
    "# SLO catalogue",
    "",
    "Generated from `infra/observability/slo.json` by `renderSloTable`; edit the JSON and rerun",
    "the SLO catalogue test to update this table.",
    "",
    `- Owner: ${catalogue.owner}`,
    `- Review cadence: ${catalogue.review_cadence}`,
    `- Error-budget policy: ${catalogue.error_budget_policy.description}`,
    "",
    "| SLO | Service | Owner | Objective | Window | SLI metric | Runbook |",
    "|---|---|---|---|---|---|---|",
  ];
  for (const service of catalogue.services) {
    lines.push(
      `| \`${service.id}\` | ${service.service} | ${service.owner} | ${service.objective.comparator} ${service.objective.target}${service.objective.unit === "percent" ? "%" : ` ${service.objective.unit}`} | ${service.window} | \`${service.sli.metric}\` | ${service.runbook_url} |`,
    );
  }
  lines.push("", "## Review cadence and error-budget policy", "", catalogue.error_budget_policy.description, "");
  return lines.join("\n");
}

/** Loads the repository catalogue, metric catalog and rule file and validates them together. */
export function validateCommittedSloCatalogue({
  root = ROOT,
  cataloguePath = DEFAULT_CATALOGUE,
  now = new Date().toISOString().slice(0, 10),
} = {}) {
  const read = (relative) => {
    const path = relative.startsWith("/") ? relative : join(root, relative);
    if (!existsSync(path)) {
      throw new Error(`cannot read ${path}`);
    }
    return readFileSync(path, "utf8");
  };
  let catalogue;
  try {
    catalogue = JSON.parse(read(cataloguePath));
  } catch (error) {
    if (error.message?.startsWith("cannot read")) {
      throw error;
    }
    throw new Error(`slo catalogue is not valid JSON (${error.message})`);
  }
  const metricCatalog = JSON.parse(read(METRIC_CATALOG));
  const alertSource = ALERT_RULES.map((file) => read(file)).join("\n");
  const runbookText = read(RUNBOOK);
  return {
    catalogue,
    violations: validateSloCatalogue(catalogue, {
      metricCatalog,
      alertSource,
      runbookText,
      root,
      exists: (path) => existsSync(join(root, path)),
    }),
    now,
  };
}
