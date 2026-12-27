// KVKK/GDPR compliance audit validation (issue 650).
//
// Two committed artefacts back the audit: the processing inventory rows in
// docs/data-processing-inventory.md (every category needs a legal basis, a retention entry and an
// evidence token that resolves to a repository path, a configuration key or a tracking issue) and
// the audit record in docs/compliance/kvkk-gdpr-audit.md (required sections, a sub-processor entry
// for every provider configured in application.yml, a tracking issue on every gap, no personal
// data, and a review date inside the documented cycle).

import { existsSync, readFileSync } from "node:fs";
import { join, resolve } from "node:path";

import { parse } from "yaml";

import { parseSections, parseTable, splitFrontMatter } from "./audit-records.mjs";
import { GateInputError } from "./gate-exit.mjs";

export const INVENTORY_DOC = "docs/data-processing-inventory.md";
export const AUDIT_DOC = "docs/compliance/kvkk-gdpr-audit.md";
export const APPLICATION_YML = "backend/identity/src/main/resources/application.yml";
export const AUDIT_TYPE = "kvkk-gdpr-compliance-audit";
export const STATUSES = ["current", "open-gaps"];
export const REQUIRED_SECTIONS = [
  "Scope",
  "Inventory verification",
  "Legal basis",
  "Retention verification",
  "Access logs and masking",
  "Deletion and anonymisation",
  "Sub-processors",
  "Transfers",
  "Open gaps",
  "Data subject request workflow",
  "Review",
];

export const PII_PATTERNS = [
  { name: "an e-mail address", pattern: /[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z]{2,}/ },
  {
    name: "an access token",
    pattern: /\b(?:gh[pousr]_[A-Za-z0-9]{20,}|sk-[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16})\b/,
  },
];

const DAY_MS = 24 * 60 * 60 * 1000;
const ISO_DATE = /^\d{4}-\d{2}-\d{2}$/;
const ISSUE_REF = /^#(\d+)$/;
const CONFIG_KEY = /^[a-z][a-z0-9-]*(\.[a-z0-9-]+)+$/i;
const PATH_HINT = /\//;

function isBlank(value) {
  return typeof value !== "string" || value.trim() === "";
}

function dayNumber(value) {
  return Math.floor(Date.parse(`${value}T00:00:00Z`) / DAY_MS);
}

/** Loads application.yml; a missing, empty or unparsable file is undecidable input. */
export function loadApplicationConfig(path) {
  let text;
  try {
    text = readFileSync(path, "utf8");
  } catch (readError) {
    throw new GateInputError(
      `kvkk-audit: cannot read ${path} (${readError.code ?? readError.message})`,
    );
  }
  if (text.trim() === "") {
    throw new GateInputError(`kvkk-audit: ${path} is empty`);
  }
  try {
    const config = parse(text);
    if (!config || typeof config !== "object" || Array.isArray(config)) {
      throw new GateInputError(`kvkk-audit: ${path} must be a YAML mapping`);
    }
    return config;
  } catch (parseError) {
    if (parseError instanceof GateInputError) {
      throw parseError;
    }
    throw new GateInputError(`kvkk-audit: ${path} is not valid YAML (${parseError.message})`);
  }
}

/** True when the dotted configuration key exists in the parsed application.yml. */
export function configKeyExists(config, key) {
  let node = config;
  for (const part of key.split(".")) {
    if (!node || typeof node !== "object" || Array.isArray(node) || !Object.hasOwn(node, part)) {
      return false;
    }
    node = node[part];
  }
  return true;
}

/**
 * The external providers this repository can be configured to send data to: every notification
 * transport under awap.notification.providers, the AI provider endpoint and the knowledge
 * embedding endpoint.
 */
export function configuredProviders(config) {
  const providers = new Set();
  const notification = config?.awap?.notification?.providers;
  if (notification && typeof notification === "object" && !Array.isArray(notification)) {
    for (const name of Object.keys(notification)) {
      if (notification[name] && typeof notification[name] === "object") {
        providers.add(name);
      }
    }
  }
  if (config?.awap?.ai?.openai && typeof config.awap.ai.openai === "object") {
    providers.add("openai");
  }
  if (config?.awap?.knowledge?.embedding && typeof config.awap.knowledge.embedding === "object") {
    providers.add("embedding");
  }
  return [...providers].sort();
}

function inventoryRows(markdown, file) {
  const start = markdown.indexOf("## Processing inventory");
  if (start < 0) {
    throw new GateInputError(`kvkk-audit: ${file} has no "## Processing inventory" section`);
  }
  const rest = markdown.slice(start + "## Processing inventory".length);
  const next = rest.search(/\n## /);
  const body = next < 0 ? rest : rest.slice(0, next);
  const table = parseTable(body);
  if (!table || !table.rows) {
    throw new GateInputError(`kvkk-audit: ${file} has no readable processing inventory table`);
  }
  const header = table.header;
  const categories = header.findIndex((cell) => /^data category$/i.test(cell));
  const legal = header.findIndex((cell) => /^legal basis/i.test(cell));
  const retention = header.findIndex((cell) => /^retention$/i.test(cell));
  const evidence = header.findIndex((cell) => /^evidence$/i.test(cell));
  const missing = [
    ["Data category", categories],
    ["Legal basis", legal],
    ["Retention", retention],
    ["Evidence", evidence],
  ]
    .filter(([, index]) => index < 0)
    .map(([name]) => name);
  if (missing.length > 0) {
    throw new GateInputError(
      `kvkk-audit: the processing inventory table is missing the column(s): ${missing.join(", ")}`,
    );
  }
  return {
    rows: table.rows.map((cells) => ({
      category: cells[categories] ?? "",
      legalBasis: cells[legal] ?? "",
      retention: cells[retention] ?? "",
      evidence: cells[evidence] ?? "",
    })),
  };
}

function evidenceTokens(cell) {
  return cell
    .split(",")
    .map((token) => token.trim())
    .filter((token) => token !== "");
}

/** Validates the inventory rows: legal basis, retention and resolvable evidence per category. */
export function validateInventory(markdown, { file = INVENTORY_DOC, exists, config, issues } = {}) {
  const violations = [];
  const { rows } = inventoryRows(markdown, file);
  if (rows.length === 0) {
    violations.push(`${file}: the processing inventory has no rows`);
    return { rows, violations };
  }
  for (const row of rows) {
    const name = row.category || "(unnamed category)";
    if (isBlank(row.category)) {
      violations.push(`${file}: a processing inventory row has no data category`);
    }
    if (isBlank(row.legalBasis) || !/(Art\.|KVKK)/.test(row.legalBasis)) {
      violations.push(`${file}: category "${name}" has no legal basis (GDPR article or KVKK clause)`);
    }
    if (isBlank(row.retention) || row.retention === "-") {
      violations.push(`${file}: category "${name}" has no retention entry`);
    }
    const tokens = evidenceTokens(row.evidence);
    if (tokens.length === 0) {
      violations.push(`${file}: category "${name}" has no evidence token`);
      continue;
    }
    for (const token of tokens) {
      const issue = ISSUE_REF.exec(token);
      if (issue) {
        if (issues && issues.get(Number(issue[1])) === "closed") {
          violations.push(`${file}: category "${name}" cites closed issue #${issue[1]}`);
        }
        continue;
      }
      const code = /^`([^`]+)`$/.exec(token);
      if (!code) {
        violations.push(
          `${file}: category "${name}" evidence "${token}" must be a backticked repository path, a configuration key or a tracking issue`,
        );
        continue;
      }
      const value = code[1];
      if (/^[a-z][a-z0-9+.-]*:/i.test(value) || value.startsWith("/") || value.includes("\\")) {
        violations.push(`${file}: category "${name}" evidence "${value}" must be a repository-relative path`);
        continue;
      }
      if (value.split("/").includes("..")) {
        violations.push(`${file}: category "${name}" evidence "${value}" must stay inside the repository`);
        continue;
      }
      if (PATH_HINT.test(value)) {
        if (exists && !exists(value)) {
          violations.push(`${file}: category "${name}" evidence path does not exist: ${value}`);
        }
      } else if (CONFIG_KEY.test(value)) {
        if (config && !configKeyExists(config, value)) {
          violations.push(`${file}: category "${name}" configuration key is not present in application.yml: ${value}`);
        }
      } else {
        violations.push(
          `${file}: category "${name}" evidence "${value}" must be a repository path or a dotted configuration key`,
        );
      }
    }
  }
  return { rows, violations };
}

/** Validates the audit record front matter, sections, gaps and sub-processor coverage. */
export function validateAuditRecord(meta, sections, text, { config, issues, now } = {}) {
  const violations = [];
  const prefix = AUDIT_DOC;
  if (meta.type !== AUDIT_TYPE) {
    violations.push(`${prefix}: type must be ${AUDIT_TYPE} (found "${String(meta.type)}")`);
  }
  if (isBlank(meta.id)) {
    violations.push(`${prefix}: "id" is required`);
  }
  if (isBlank(meta.owner)) {
    violations.push(`${prefix}: "owner" must name the accountable role`);
  }
  const reviewed = typeof meta.reviewed_at === "string" ? meta.reviewed_at : null;
  const cycle = Number.isInteger(meta.review_cycle_days) ? meta.review_cycle_days : null;
  if (cycle === null || cycle <= 0) {
    violations.push(`${prefix}: "review_cycle_days" must be a positive integer`);
  }
  if (reviewed === null || !ISO_DATE.test(reviewed) || Number.isNaN(Date.parse(`${reviewed}T00:00:00Z`))) {
    violations.push(`${prefix}: "reviewed_at" must be an ISO date (YYYY-MM-DD)`);
  } else if (now && reviewed > now) {
    violations.push(`${prefix}: reviewed_at ${reviewed} is in the future`);
  } else if (now && cycle !== null && cycle > 0) {
    const age = dayNumber(now) - dayNumber(reviewed);
    if (age > cycle) {
      violations.push(
        `${prefix}: the review is ${age} days old; the documented review cycle is ${cycle} days`,
      );
    }
  }
  if (!STATUSES.includes(meta.status)) {
    violations.push(`${prefix}: "status" must be current or open-gaps (found "${String(meta.status)}")`);
  }
  for (const heading of REQUIRED_SECTIONS) {
    const body = sections.get(heading);
    if (body === undefined) {
      violations.push(`${prefix}: required section "## ${heading}" is missing`);
    } else if (body === "") {
      violations.push(`${prefix}: required section "## ${heading}" is empty`);
    }
  }

  const gaps = Array.isArray(meta.gaps) ? meta.gaps : null;
  if (gaps === null) {
    violations.push(`${prefix}: "gaps" must be a list (use an empty list when there are none)`);
  } else {
    for (const gap of gaps) {
      const id = gap?.id ?? "(no id)";
      if (typeof gap?.id !== "string" || !/^G\d+$/.test(gap.id)) {
        violations.push(`${prefix}: gap id "${String(gap?.id)}" must look like G1`);
      }
      if (isBlank(gap?.statement)) {
        violations.push(`${prefix}: gap ${id} has no statement`);
      }
      const match = ISSUE_REF.exec(String(gap?.issue ?? ""));
      if (!match) {
        violations.push(`${prefix}: gap ${id} has no tracking issue (#123)`);
      } else if (issues && issues.get(Number(match[1])) === "closed") {
        violations.push(`${prefix}: gap ${id} tracks closed issue #${match[1]}`);
      }
    }
    if (meta.status === "current" && gaps.length > 0) {
      violations.push(`${prefix}: status is current but ${gaps.length} gap(s) are open`);
    }
    if (meta.status === "open-gaps" && gaps.length === 0) {
      violations.push(`${prefix}: status is open-gaps but no gap is listed`);
    }
  }

  const subProcessors = Array.isArray(meta.sub_processors) ? meta.sub_processors : null;
  if (subProcessors === null || subProcessors.length === 0) {
    violations.push(`${prefix}: "sub_processors" must list every configured external provider`);
  } else {
    const listed = new Set();
    for (const entry of subProcessors) {
      const id = entry?.id ?? "(no id)";
      if (typeof entry?.id !== "string" || !/^[a-z][a-z0-9-]*$/.test(entry.id)) {
        violations.push(`${prefix}: sub-processor id "${String(entry?.id)}" must be a lowercase slug`);
      } else if (listed.has(entry.id)) {
        violations.push(`${prefix}: duplicate sub-processor id ${entry.id}`);
      } else {
        listed.add(entry.id);
      }
      for (const field of ["provider", "purpose", "transfer"]) {
        if (isBlank(entry?.[field])) {
          violations.push(`${prefix}: sub-processor ${id} has no ${field}`);
        }
      }
    }
    for (const provider of configuredProviders(config ?? {})) {
      if (!listed.has(provider)) {
        violations.push(
          `${prefix}: configured provider "${provider}" is missing from the sub-processor list`,
        );
      }
    }
  }

  for (const { name, pattern } of PII_PATTERNS) {
    if (pattern.test(text ?? "")) {
      violations.push(`${prefix}: the record contains ${name}; use synthetic or redacted references only`);
    }
  }
  return violations;
}

/** The data categories of the inventory that the audit record must cover. */
export function inventoryCategories(markdown) {
  return inventoryRows(markdown, INVENTORY_DOC).rows.map((row) => row.category);
}

export function checkKvkkAudit({ root, now, inventoryPath, auditPath, issues } = {}) {
  const base = resolve(root ?? ".");
  const config = loadApplicationConfig(resolve(base, APPLICATION_YML));
  const inventoryFile = resolve(base, inventoryPath ?? INVENTORY_DOC);
  const auditFile = resolve(base, auditPath ?? AUDIT_DOC);
  const read = (file, label) => {
    let text;
    try {
      text = readFileSync(file, "utf8");
    } catch (readError) {
      throw new GateInputError(`kvkk-audit: cannot read ${label} (${readError.code ?? readError.message})`);
    }
    if (text.trim() === "") {
      throw new GateInputError(`kvkk-audit: ${label} is empty`);
    }
    return text;
  };
  const inventory = read(inventoryFile, inventoryPath ?? INVENTORY_DOC);
  const audit = read(auditFile, auditPath ?? AUDIT_DOC);
  const exists = (path) => existsSync(join(base, path));
  const inventoryResult = validateInventory(inventory, {
    file: inventoryPath ?? INVENTORY_DOC,
    exists,
    config,
    issues,
  });
  const violations = [...inventoryResult.violations];

  const { meta, body, error } = splitFrontMatter(audit);
  if (error) {
    violations.push(`${AUDIT_DOC}: ${error}`);
  } else {
    const sections = parseSections(body);
    violations.push(...validateAuditRecord(meta, sections, audit, { config, issues, now }));
    const verification = sections.get("Inventory verification") ?? "";
    for (const category of inventoryResult.rows.map((row) => row.category)) {
      if (category && !verification.includes(category)) {
        violations.push(
          `${AUDIT_DOC}: "Inventory verification" does not cover the inventory category "${category}"`,
        );
      }
    }
  }
  return { categories: inventoryResult.rows.length, violations };
}
