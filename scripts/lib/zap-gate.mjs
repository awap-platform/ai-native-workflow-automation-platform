// ZAP DAST gate: report parsing, accepted-findings baseline and evaluation (issue 657).
//
// The scan writes the ZAP JSON report. This module parses the report fail-closed, validates the
// versioned accepted-findings baseline (owner, expiry) and blocks on any new High or Medium
// finding plus any expired or malformed baseline entry.

import { GateInputError } from "./gate-exit.mjs";

export const RISK_BY_CODE = { 0: "Informational", 1: "Low", 2: "Medium", 3: "High" };
export const BLOCKING_RISKS = new Set(["Medium", "High"]);
export const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;

export function isIsoDate(value) {
  if (typeof value !== "string" || !ISO_DATE.test(value)) {
    return false;
  }
  const parsed = new Date(`${value}T00:00:00Z`);
  return !Number.isNaN(parsed.getTime()) && parsed.toISOString().slice(0, 10) === value;
}

function parseJson(text, source, label) {
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (error) {
    throw new GateInputError(`${source}: ${label} is not valid JSON (${error.message})`);
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new GateInputError(`${source}: ${label} must be a JSON object`);
  }
  return parsed;
}

function riskOf(alert, source) {
  const code = String(alert.riskcode ?? "").trim();
  if (code in RISK_BY_CODE) {
    return RISK_BY_CODE[code];
  }
  const desc = String(alert.riskdesc ?? "").trim();
  const word = desc.split(/\s+/)[0];
  if (Object.values(RISK_BY_CODE).includes(word)) {
    return word;
  }
  throw new GateInputError(`${source}: alert ${alert.pluginid ?? "?"} has an unknown risk level`);
}

/** Parses a ZAP baseline/full JSON report; missing, empty or malformed input is undecidable. */
export function parseZapReport(text, source = "ZAP report") {
  const document = parseJson(text, source, "ZAP report");
  if (!Array.isArray(document.site)) {
    throw new GateInputError(`${source}: ZAP report has no site array`);
  }
  if (document.site.length === 0) {
    throw new GateInputError(`${source}: ZAP report did not cover any target site`);
  }
  const sites = [];
  const findings = [];
  for (const site of document.site) {
    if (!site || typeof site !== "object") {
      throw new GateInputError(`${source}: ZAP report site entry is not an object`);
    }
    const siteUrl = String(site["@name"] ?? "").trim();
    if (!siteUrl) {
      throw new GateInputError(`${source}: ZAP report site entry has no @name target`);
    }
    sites.push(siteUrl);
    const alerts = site.alerts ?? [];
    if (!Array.isArray(alerts)) {
      throw new GateInputError(`${source}: ZAP report site alerts is not an array`);
    }
    for (const alert of alerts) {
      if (!alert || typeof alert !== "object") {
        throw new GateInputError(`${source}: ZAP report alert entry is not an object`);
      }
      const risk = riskOf(alert, source);
      const pluginId = String(alert.pluginid ?? "").trim();
      if (!pluginId) {
        throw new GateInputError(`${source}: ZAP report alert has no pluginid`);
      }
      const instances = Array.isArray(alert.instances) ? alert.instances : [];
      if (instances.length === 0) {
        findings.push({
          pluginId,
          alert: String(alert.alert ?? "").trim(),
          risk,
          url: siteUrl,
          method: "-",
        });
        continue;
      }
      for (const instance of instances) {
        const url = String(instance?.uri ?? siteUrl).trim() || siteUrl;
        findings.push({
          pluginId,
          alert: String(alert.alert ?? "").trim(),
          risk,
          url,
          method: String(instance?.method ?? "-").trim() || "-",
        });
      }
    }
  }
  const testedUrls = [...new Set([...sites, ...findings.map((finding) => finding.url)])].sort();
  return { sites, findings, testedUrls };
}

/** Parses the accepted-findings baseline JSON; malformed input is undecidable. */
export function parseBaseline(text, source = "ZAP baseline") {
  const document = parseJson(text, source, "baseline");
  if (!Array.isArray(document.entries)) {
    throw new GateInputError(`${source}: baseline has no entries array`);
  }
  return document;
}

/** Validates baseline entries: each needs plugin_id, owner, reason and a valid expiry date. */
export function validateBaseline(document, now, source = "ZAP baseline") {
  const violations = [];
  const valid = [];
  document.entries.forEach((entry, index) => {
    const label = entry?.plugin_id ? `baseline entry ${entry.plugin_id}` : `baseline entry ${index + 1}`;
    if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
      violations.push(`${source}: ${label} is not an object`);
      return;
    }
    const pluginId = String(entry.plugin_id ?? "").trim();
    if (!pluginId) {
      violations.push(`${source}: ${label} has no plugin_id`);
    }
    if (!String(entry.owner ?? "").trim()) {
      violations.push(`${source}: ${label} has no owner`);
    }
    if (!String(entry.reason ?? "").trim()) {
      violations.push(`${source}: ${label} has no reason`);
    }
    if (!isIsoDate(entry.expires)) {
      violations.push(`${source}: ${label} has no valid expiry date`);
    } else if (entry.expires < now) {
      violations.push(`${source}: ${label} expired on ${entry.expires} (owner: ${entry.owner ?? "-"})`);
    }
    if (!pluginId || !String(entry.owner ?? "").trim() || !String(entry.reason ?? "").trim() || !isIsoDate(entry.expires) || entry.expires < now) {
      return;
    }
    valid.push({
      pluginId,
      alert: String(entry.alert ?? "").trim(),
      url: String(entry.url ?? "").trim(),
      owner: String(entry.owner).trim(),
      reason: String(entry.reason).trim(),
      expires: entry.expires,
    });
  });
  return { valid, violations };
}

function baselineMatches(entry, finding) {
  if (entry.pluginId !== finding.pluginId) {
    return false;
  }
  return entry.url === "" || entry.url === "*" || entry.url === finding.url;
}

/** Evaluates a ZAP report against the accepted baseline and returns the gate decision. */
export function evaluateZapGate({ reportText, baselineText, now = new Date().toISOString().slice(0, 10) }) {
  if (!isIsoDate(now)) {
    throw new GateInputError("zap-gate: now must be an ISO date (YYYY-MM-DD)");
  }
  const report = parseZapReport(reportText);
  const baselineDocument = parseBaseline(baselineText);
  const baseline = validateBaseline(baselineDocument, now);
  const counts = { Informational: 0, Low: 0, Medium: 0, High: 0 };
  const accepted = [];
  const blocking = [];
  for (const finding of report.findings) {
    counts[finding.risk] += 1;
    const match = baseline.valid.find((entry) => baselineMatches(entry, finding));
    if (match) {
      accepted.push({ finding, entry: match });
    } else if (BLOCKING_RISKS.has(finding.risk)) {
      blocking.push(finding);
    }
  }
  return {
    now,
    sites: report.sites,
    testedUrls: report.testedUrls,
    findings: report.findings,
    counts,
    accepted,
    blocking,
    baselineViolations: baseline.violations,
    pass: blocking.length === 0 && baseline.violations.length === 0,
  };
}

/** Renders the Markdown summary shown in the job log/step summary and uploaded artifact. */
export function renderSummary(result) {
  const lines = [
    "## ZAP DAST gate",
    "",
    `- Targets: ${result.sites.join(", ")}`,
    `- Findings: High ${result.counts.High}, Medium ${result.counts.Medium}, Low ${result.counts.Low}, Informational ${result.counts.Informational}`,
    `- Blocking new High/Medium findings: ${result.blocking.length}`,
    `- Accepted baseline matches: ${result.accepted.length}`,
    `- Baseline violations: ${result.baselineViolations.length}`,
    `- Gate result: ${result.pass ? "PASS" : "FAIL"}`,
    "",
    "### Blocking findings",
    "",
  ];
  if (result.blocking.length === 0) {
    lines.push("None.");
  } else {
    lines.push("| Risk | Plugin | Alert | URL | Method |", "|---|---|---|---|---|");
    for (const finding of result.blocking) {
      lines.push(
        `| ${finding.risk} | ${finding.pluginId} | ${finding.alert} | ${finding.url} | ${finding.method} |`,
      );
    }
  }
  lines.push("", "### Accepted findings", "");
  if (result.accepted.length === 0) {
    lines.push("None.");
  } else {
    lines.push("| Risk | Plugin | Alert | URL | Owner | Expires |", "|---|---|---|---|---|---|");
    for (const { finding, entry } of result.accepted) {
      lines.push(
        `| ${finding.risk} | ${finding.pluginId} | ${finding.alert} | ${finding.url} | ${entry.owner} | ${entry.expires} |`,
      );
    }
  }
  lines.push("", "### Baseline violations", "");
  if (result.baselineViolations.length === 0) {
    lines.push("None.");
  } else {
    for (const violation of result.baselineViolations) {
      lines.push(`- ${violation}`);
    }
  }
  lines.push("", "### Tested URLs", "");
  for (const url of result.testedUrls) {
    lines.push(`- ${url}`);
  }
  lines.push("");
  return lines.join("\n");
}
