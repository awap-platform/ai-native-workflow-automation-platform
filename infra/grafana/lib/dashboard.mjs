// Dashboard validation helpers (issue #660): duplicate ids/titles, catalogued metrics and SLO
// panel-to-catalogue cross-checks shared by the dashboard tests.
import { metricBase, metricTokens } from "./metrics.mjs";

const SLO_TOKEN = /awap:slo:[a-z0-9_:]+/g;

export function validateDashboard(dashboard, { metricCatalog, sloCatalogue } = {}) {
  const violations = [];
  if (!dashboard || !Array.isArray(dashboard.panels)) {
    return ["dashboard has no panels array"];
  }
  const ids = new Set();
  const titles = new Set();
  const catalog = new Set((metricCatalog?.metrics ?? []).map((entry) => metricBase(entry.name)));
  const slos = new Map((sloCatalogue?.services ?? []).map((service) => [service.id, service]));
  const recordingRules = new Set(sloCatalogue?.recording_rules ?? []);
  for (const panel of dashboard.panels) {
    if (ids.has(panel.id)) {
      violations.push(`duplicate panel id ${panel.id}`);
    }
    ids.add(panel.id);
    if (titles.has(panel.title)) {
      violations.push(`duplicate panel title ${panel.title}`);
    }
    titles.add(panel.title);
    if (!Array.isArray(panel.targets) || panel.targets.length === 0) {
      violations.push(`${panel.title}: panel has no targets`);
      continue;
    }
    for (const target of panel.targets) {
      const expr = String(target.expr ?? "");
      if (expr.trim() === "") {
        violations.push(`${panel.title}: empty query target`);
        continue;
      }
      for (const token of metricTokens(expr)) {
        if (!catalog.has(metricBase(token))) {
          violations.push(`${panel.title}: uncatalogued metric ${token}`);
        }
      }
      for (const token of expr.match(SLO_TOKEN) ?? []) {
        if (!recordingRules.has(token)) {
          violations.push(`${panel.title}: unknown SLO recording rule ${token}`);
        }
      }
    }
    if (panel.sloId !== undefined) {
      const slo = slos.get(panel.sloId);
      if (!slo) {
        violations.push(`${panel.title}: unknown SLO id ${panel.sloId}`);
      } else if (!String(panel.title).toLowerCase().includes(String(slo.title).toLowerCase())) {
        violations.push(
          `${panel.title}: SLO panel title does not match catalogue title ${slo.title}`,
        );
      }
    } else if (String(panel.title).startsWith("SLO:")) {
      violations.push(`${panel.title}: SLO panel has no sloId linked to the catalogue`);
    }
  }
  return violations;
}

/** Panel titles listed in the operations runbook SLO panel note. */
export function runbookSloPanels(runbookText) {
  return [...String(runbookText).matchAll(/`(SLO: [^`]+)`/g)].map((match) => match[1]);
}
