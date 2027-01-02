// Operations incident records, alert-to-incident opening, postmortem generation and validation
// (issue #663). Records live under docs/incidents as Markdown with simple YAML front matter.
import { createHash } from "node:crypto";
import {
  existsSync,
  mkdirSync,
  readFileSync,
  readdirSync,
  writeFileSync,
} from "node:fs";
import { basename, dirname, join, resolve } from "node:path";

export const SEVERITIES = ["SEV1", "SEV2", "SEV3"];
export const CLASSIFICATIONS = [
  "TENANT_WIDE_OUTAGE",
  "DATA_LOSS",
  "SECURITY_EVENT",
  "DEGRADED_CORE_WORKFLOW",
  "SINGLE_TENANT_INCONVENIENCE",
];
export const STATUSES = ["OPEN", "ACKNOWLEDGED", "RESOLVED", "CLOSED"];
const ACTION_STATUSES = ["OPEN", "IN_PROGRESS", "DONE", "CLOSED"];
const REQUIRED_META = [
  "id",
  "status",
  "severity",
  "classification",
  "owner",
  "opened_at",
  "response_due",
  "resolution_due",
  "alert",
  "alert_fingerprint",
  "alert_link",
  "runbook_link",
];
const UTC_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,6})?Z$/;
const INCIDENT_FILE = /^INC-(\d{4})-(\d{3})\.md$/;
const POSTMORTEM_FILE = /^INC-\d{4}-\d{3}-postmortem\.md$/;
const CREDENTIAL_PATTERNS = [
  /(?:password|passwd|api[_-]?key|access[_-]?key|secret[_-]?key|token)\s*[:=]\s*["']?[A-Za-z0-9+/=_-]{8,}/i,
  /-----BEGIN [A-Z ]*PRIVATE KEY-----/,
  /Bearer\s+[A-Za-z0-9._-]{12,}/,
];
const PERSONAL_CONTACT_PATTERNS = [
  /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/,
  /(?:phone|tel|telephone|mobile|whatsapp)\s*[:=]?\s*\+?\d[\d ()-]{7,}\d/i,
];
const POSTMORTEM_SECTIONS = ["Impact", "Timeline", "Root Cause", "Contributing Factors", "Corrective Actions"];
const DEFAULT_RUNBOOK =
  "https://github.com/awap-platform/ai-native-workflow-automation-platform/blob/main/docs/operations-runbook.md#o15--on-call-incident-response-and-dr";

export class IncidentError extends Error {}

function assertUtc(value, label) {
  if (typeof value !== "string" || !UTC_INSTANT.test(value) || !Number.isFinite(Date.parse(value))) {
    throw new IncidentError(`${label} must be a UTC ISO-8601 instant ending in Z (got ${JSON.stringify(value)})`);
  }
  return value;
}

function isValidUtc(value) {
  return typeof value === "string" && UTC_INSTANT.test(value) && Number.isFinite(Date.parse(value));
}

export function addBusinessDays(utcInstant, days) {
  assertUtc(utcInstant, "timestamp");
  const date = new Date(utcInstant);
  let remaining = days;
  while (remaining > 0) {
    date.setUTCDate(date.getUTCDate() + 1);
    const day = date.getUTCDay();
    if (day !== 0 && day !== 6) {
      remaining -= 1;
    }
  }
  return date.toISOString().replace(/\.\d{3}Z$/, "Z");
}

export function addMinutes(utcInstant, minutes) {
  assertUtc(utcInstant, "timestamp");
  return new Date(Date.parse(utcInstant) + minutes * 60_000).toISOString().replace(/\.\d{3}Z$/, "Z");
}

export function deadlinesFor(severity, openedAt) {
  assertUtc(openedAt, "opened_at");
  if (severity === "SEV1") {
    return {
      response_due: addMinutes(openedAt, 15),
      resolution_due: addMinutes(openedAt, 240),
      postmortem_due: addBusinessDays(openedAt, 5),
    };
  }
  if (severity === "SEV2") {
    return {
      response_due: addMinutes(openedAt, 60),
      resolution_due: addBusinessDays(openedAt, 1),
      postmortem_due: addBusinessDays(openedAt, 5),
    };
  }
  if (severity === "SEV3") {
    return {
      response_due: addBusinessDays(openedAt, 1),
      resolution_due: addMinutes(openedAt, 7 * 24 * 60),
      postmortem_due: null,
    };
  }
  throw new IncidentError(`invalid severity: ${severity}`);
}

export function containsCredentialPattern(text) {
  return CREDENTIAL_PATTERNS.some((pattern) => pattern.test(String(text)));
}

export function containsPersonalContact(text) {
  return PERSONAL_CONTACT_PATTERNS.some((pattern) => pattern.test(String(text)));
}

export function parseFrontMatter(text) {
  const match = String(text).match(/^---\r?\n([\s\S]*?)\r?\n---\r?\n([\s\S]*)$/);
  if (!match) {
    throw new IncidentError("record is missing YAML front matter delimited by ---");
  }
  const meta = {};
  for (const line of match[1].split(/\r?\n/)) {
    if (!line.trim()) {
      continue;
    }
    const separator = line.indexOf(":");
    if (separator <= 0) {
      throw new IncidentError(`invalid front matter line: ${line}`);
    }
    const key = line.slice(0, separator).trim();
    let value = line.slice(separator + 1).trim();
    if (
      (value.startsWith('"') && value.endsWith('"')) ||
      (value.startsWith("'") && value.endsWith("'"))
    ) {
      value = value.slice(1, -1);
    }
    meta[key] = value;
  }
  return { meta, body: match[2] };
}

function orderedMeta(meta) {
  const order = [
    ...REQUIRED_META,
    "postmortem",
    "closed_at",
  ];
  const keys = [...new Set([...order.filter((key) => meta[key] !== undefined), ...Object.keys(meta)])];
  return keys.map((key) => `${key}: ${meta[key]}`).join("\n");
}

export function serializeRecord(meta, body) {
  return `---\n${orderedMeta(meta)}\n---\n${body.startsWith("\n") ? body : `\n${body}`}`;
}

export function section(body, title) {
  const lines = String(body).split(/\r?\n/);
  const heading = `## ${title}`;
  const start = lines.findIndex((line) => line.trim() === heading);
  if (start < 0) {
    return null;
  }
  const collected = [];
  for (const line of lines.slice(start + 1)) {
    if (/^## /.test(line)) {
      break;
    }
    collected.push(line);
  }
  return collected.join("\n").trim();
}

export function parseTimeline(body) {
  const block = section(body, "Timeline") ?? "";
  return block
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.startsWith("- "))
    .map((line) => {
      const match = line.match(/^- (\S+) \| ([A-Z0-9_]+) \| (.+)$/);
      if (!match) {
        return { invalid: line };
      }
      return { at: match[1], type: match[2], message: match[3].trim() };
    });
}

export function parseCorrectiveActions(body) {
  const block = section(body, "Corrective Actions");
  if (block === null) {
    return { present: false, rows: [] };
  }
  const rows = block
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.startsWith("|"))
    .filter((line) => !/^\|\s*-+/.test(line))
    .slice(1)
    .map((line) =>
      line
        .replace(/^\|/, "")
        .replace(/\|$/, "")
        .split("|")
        .map((cell) => cell.trim()),
    );
  return { present: true, rows };
}

export function appendTimelineEvent(text, { at, type, message }) {
  assertUtc(at, "timeline event timestamp");
  if (!/^[A-Z0-9_]+$/.test(String(type ?? ""))) {
    throw new IncidentError("timeline event type must be uppercase letters, digits or underscores");
  }
  if (!message || !String(message).trim()) {
    throw new IncidentError("timeline event message is required");
  }
  if (containsCredentialPattern(message)) {
    throw new IncidentError("timeline event must not contain a credential pattern");
  }
  if (containsPersonalContact(message)) {
    throw new IncidentError("timeline event must not contain personal contact data");
  }
  const { meta, body } = parseFrontMatter(text);
  const eventLine = `- ${at} | ${type} | ${message.trim()}`;
  const existing = section(body, "Timeline");
  if (existing === null) {
    throw new IncidentError("record is missing the Timeline section");
  }
  const updatedBlock = existing ? `${existing}\n${eventLine}` : eventLine;
  const updatedBody = body.replace(
    /(^## Timeline\s*$)([\s\S]*?)(?=^## |\s*$)/m,
    `$1\n\n${updatedBlock}\n`,
  );
  return serializeRecord(meta, updatedBody);
}

export function alertFingerprint(alert) {
  if (!alert || typeof alert !== "object" || Array.isArray(alert)) {
    throw new IncidentError("alert payload is required and must be a JSON object");
  }
  if (typeof alert.fingerprint === "string" && alert.fingerprint.trim()) {
    const trimmed = alert.fingerprint.trim();
    return trimmed.startsWith("sha256:") ? trimmed : `sha256:${trimmed}`;
  }
  if (typeof alert.alertname !== "string" || !alert.alertname.trim()) {
    throw new IncidentError("alert payload is missing alertname");
  }
  const labels = alert.labels && typeof alert.labels === "object" ? alert.labels : {};
  const canonical = JSON.stringify(
    Object.fromEntries(Object.entries(labels).sort(([a], [b]) => a.localeCompare(b))),
  );
  return `sha256:${createHash("sha256").update(`${alert.alertname}|${canonical}`).digest("hex").slice(0, 32)}`;
}

export function alertLink(alert, alertname) {
  if (typeof alert.generatorURL === "string" && /^https?:\/\//.test(alert.generatorURL)) {
    return alert.generatorURL;
  }
  const base = process.env.PROMETHEUS_BASE_URL ?? "https://prometheus.example.com";
  return `${base.replace(/\/+$/, "")}/alerts?alertname=${encodeURIComponent(alertname)}`;
}

export function renderIncidentRecord(meta, body) {
  const defaultBody = `\n# Incident ${meta.id}\n\n## Impact\n\nCritical alert \`${meta.alert}\` opened this incident for ${meta.classification}. Describe affected tenants and user journeys here without confidential breach details.\n\n## Timeline\n\n- ${meta.opened_at} | OPENED | Critical alert ${meta.alert} opened this incident (${meta.alert_fingerprint.slice(0, 18)}).\n\n## Root Cause\n\nTBD\n\n## Contributing Factors\n\nTBD\n\n## Corrective Actions\n\n| Action | Owner | Due | Status |\n|---|---|---|---|\n| TBD | ${meta.owner} | ${meta.resolution_due.slice(0, 10)} | OPEN |\n`;
  return serializeRecord(meta, body ?? defaultBody);
}

function listIncidentFiles(incidentsDir) {
  if (!existsSync(incidentsDir)) {
    return [];
  }
  return readdirSync(incidentsDir)
    .filter((name) => INCIDENT_FILE.test(name))
    .sort()
    .map((name) => join(incidentsDir, name));
}

function nextIncidentId(incidentsDir, year) {
  let max = 0;
  for (const file of listIncidentFiles(incidentsDir)) {
    const match = basename(file).match(INCIDENT_FILE);
    if (match && Number(match[1]) === year) {
      max = Math.max(max, Number(match[2]));
    }
  }
  return `INC-${year}-${String(max + 1).padStart(3, "0")}`;
}

export function openIncident({
  root,
  alert,
  now = new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
  owner = "primary-a",
  classification = "TENANT_WIDE_OUTAGE",
  runbookUrl = DEFAULT_RUNBOOK,
  dedupeWindowHours = 24,
}) {
  if (!root) {
    throw new IncidentError("root directory is required");
  }
  if (!alert || typeof alert !== "object" || Array.isArray(alert) || Object.keys(alert).length === 0) {
    throw new IncidentError("alert payload is required and must be a JSON object");
  }
  if (typeof alert.alertname !== "string" || !alert.alertname.trim()) {
    throw new IncidentError("alert payload is missing alertname");
  }
  const severity = String(alert.severity ?? "").toLowerCase();
  if (severity !== "critical") {
    throw new IncidentError(`only critical alerts open incidents (got severity ${alert.severity ?? "missing"})`);
  }
  assertUtc(now, "now");
  if (!SEVERITIES.includes(alert.operationalSeverity ?? "SEV1")) {
    throw new IncidentError(`invalid operational severity ${alert.operationalSeverity}`);
  }
  if (!CLASSIFICATIONS.includes(classification)) {
    throw new IncidentError(`invalid classification ${classification}`);
  }
  if (!owner || !String(owner).trim()) {
    throw new IncidentError("owner is required");
  }
  if (containsCredentialPattern(`${owner} ${runbookUrl}`) || containsPersonalContact(`${owner} ${runbookUrl}`)) {
    throw new IncidentError("incident fields must not contain credential patterns or personal contact data");
  }
  const incidentsDir = join(root, "docs/incidents");
  mkdirSync(incidentsDir, { recursive: true });
  const fingerprint = alertFingerprint(alert);
  const windowMs = dedupeWindowHours * 60 * 60 * 1000;
  for (const file of listIncidentFiles(incidentsDir)) {
    try {
      const { meta } = parseFrontMatter(readFileSync(file, "utf8"));
      if (meta.alert_fingerprint !== fingerprint) {
        continue;
      }
      const opened = Date.parse(meta.opened_at);
      if (Number.isFinite(opened) && Math.abs(Date.parse(now) - opened) < windowMs) {
        return {
          created: false,
          deduplicated: true,
          incidentPath: file,
          id: meta.id,
          severity: meta.severity,
          record: readFileSync(file, "utf8"),
        };
      }
    } catch {
      // A broken record is reported by check-incidents; dedupe ignores it.
    }
  }
  const year = new Date(now).getUTCFullYear();
  const id = nextIncidentId(incidentsDir, year);
  const operationalSeverity = alert.operationalSeverity ?? "SEV1";
  const deadlines = deadlinesFor(operationalSeverity, now);
  const meta = {
    id,
    status: "OPEN",
    severity: operationalSeverity,
    classification,
    owner,
    opened_at: now,
    response_due: deadlines.response_due,
    resolution_due: deadlines.resolution_due,
    ...(deadlines.postmortem_due ? { postmortem_due: deadlines.postmortem_due } : {}),
    alert: alert.alertname,
    alert_fingerprint: fingerprint,
    alert_link: alertLink(alert, alert.alertname),
    runbook_link: runbookUrl,
  };
  const record = renderIncidentRecord(meta);
  const incidentPath = join(incidentsDir, `${id}.md`);
  writeFileSync(incidentPath, record);
  return { created: true, deduplicated: false, incidentPath, id, severity: operationalSeverity, record };
}

export function validatePostmortem(text) {
  const violations = [];
  for (const heading of POSTMORTEM_SECTIONS) {
    if (!new RegExp(`^## ${heading}\\s*$`, "m").test(text)) {
      violations.push(`postmortem is missing section ${heading}`);
    }
  }
  const actions = parseCorrectiveActions(text);
  if (!actions.present || actions.rows.length === 0) {
    violations.push("postmortem has no corrective actions table");
  } else {
    for (const [index, row] of actions.rows.entries()) {
      if (row.length < 4 || row.slice(0, 4).some((cell) => !cell)) {
        violations.push(`corrective action ${index + 1} must have action, owner, due and status`);
        continue;
      }
      const [action, owner, due, status] = row;
      if (action === "TBD" || !action) {
        violations.push(`corrective action ${index + 1} has no action`);
      }
      if (owner === "TBD" || !owner) {
        violations.push(`corrective action ${index + 1} has no owner`);
      }
      if (!due || !/^\d{4}-\d{2}-\d{2}/.test(due)) {
        violations.push(`corrective action ${index + 1} has no valid due date`);
      }
      if (!ACTION_STATUSES.includes(status)) {
        violations.push(`corrective action ${index + 1} has invalid status ${status}`);
      }
    }
  }
  const timeline = parseTimeline(text);
  if (timeline.length === 0) {
    violations.push("postmortem timeline has no events");
  }
  const cause = section(text, "Root Cause");
  if (!cause || cause === "TBD") {
    violations.push("postmortem root cause is required");
  }
  const factors = section(text, "Contributing Factors");
  if (!factors || factors === "TBD") {
    violations.push("postmortem contributing factors are required");
  }
  if (containsCredentialPattern(text)) {
    violations.push("postmortem contains a credential pattern");
  }
  if (containsPersonalContact(text)) {
    violations.push("postmortem contains personal contact data");
  }
  return violations;
}

export function generatePostmortem({
  incidentText,
  rootCause,
  contributingFactors,
  actions,
  generatedAt = new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
  templateText,
}) {
  const { meta, body } = parseFrontMatter(incidentText);
  if (!SEVERITIES.includes(meta.severity)) {
    throw new IncidentError(`invalid severity ${meta.severity}`);
  }
  assertUtc(generatedAt, "generatedAt");
  if (!rootCause || !String(rootCause).trim() || String(rootCause).trim() === "TBD") {
    throw new IncidentError("postmortem requires a root cause");
  }
  if (!contributingFactors || !String(contributingFactors).trim() || String(contributingFactors).trim() === "TBD") {
    throw new IncidentError("postmortem requires contributing factors");
  }
  if (!Array.isArray(actions) || actions.length === 0) {
    throw new IncidentError("postmortem requires at least one corrective action with an owner and due date");
  }
  for (const [index, action] of actions.entries()) {
    if (!action || !String(action.action ?? "").trim() || !String(action.owner ?? "").trim()) {
      throw new IncidentError(`corrective action ${index + 1} requires an action and an owner`);
    }
    if (!action.due || !/^\d{4}-\d{2}-\d{2}/.test(String(action.due))) {
      throw new IncidentError(`corrective action ${index + 1} requires a due date`);
    }
    if (!ACTION_STATUSES.includes(action.status ?? "OPEN")) {
      throw new IncidentError(`corrective action ${index + 1} has invalid status ${action.status}`);
    }
  }
  const timeline = parseTimeline(body);
  if (timeline.length === 0) {
    throw new IncidentError("incident record has no captured timeline events");
  }
  const template =
    templateText ??
    `# Incident postmortem {{id}}\n\n- Severity: {{severity}}\n- Classification: {{classification}}\n- Owner: {{owner}}\n- Opened at: {{opened_at}}\n- Closed at: {{closed_at}}\n\n## Impact\n\n{{impact}}\n\n## Timeline\n\n{{timeline}}\n\n## Root Cause\n\n{{root_cause}}\n\n## Contributing Factors\n\n{{contributing_factors}}\n\n## Corrective Actions\n\n| Action | Owner | Due | Status |\n|---|---|---|---|\n{{corrective_actions}}\n`;
  const impact = section(body, "Impact") ?? "Impact recorded in the incident record.";
  const rendered = template
    .replaceAll("{{id}}", meta.id)
    .replaceAll("{{severity}}", meta.severity)
    .replaceAll("{{classification}}", meta.classification)
    .replaceAll("{{owner}}", meta.owner)
    .replaceAll("{{opened_at}}", meta.opened_at)
    .replaceAll("{{closed_at}}", generatedAt)
    .replaceAll("{{impact}}", impact)
    .replaceAll(
      "{{timeline}}",
      timeline
        .map((event) =>
          event.invalid ? event.invalid : `- ${event.at} | ${event.type} | ${event.message}`,
        )
        .join("\n"),
    )
    .replaceAll("{{root_cause}}", String(rootCause).trim())
    .replaceAll("{{contributing_factors}}", String(contributingFactors).trim())
    .replaceAll(
      "{{corrective_actions}}",
      actions
        .map((action) => `| ${action.action} | ${action.owner} | ${action.due} | ${action.status ?? "OPEN"} |`)
        .join("\n"),
    );
  const violations = validatePostmortem(rendered);
  if (violations.length > 0) {
    throw new IncidentError(`generated postmortem is invalid: ${violations.join("; ")}`);
  }
  return rendered;
}

export function closeIncident({ root, incidentPath, postmortemPath, now = new Date().toISOString().replace(/\.\d{3}Z$/, "Z") }) {
  assertUtc(now, "closed_at");
  const text = readFileSync(incidentPath, "utf8");
  const { meta, body } = parseFrontMatter(text);
  if (meta.status === "CLOSED") {
    return { meta, alreadyClosed: true };
  }
  if (meta.severity !== "SEV3") {
    const resolvedPath = postmortemPath
      ? resolve(postmortemPath)
      : meta.postmortem
        ? resolve(dirname(incidentPath), meta.postmortem)
        : null;
    if (!resolvedPath || !existsSync(resolvedPath)) {
      throw new IncidentError("postmortem is required before closure for SEV1 and SEV2 incidents");
    }
    const postmortemText = readFileSync(resolvedPath, "utf8");
    const violations = validatePostmortem(postmortemText);
    if (violations.length > 0) {
      throw new IncidentError(`postmortem is invalid: ${violations.join("; ")}`);
    }
    meta.postmortem = basename(resolvedPath);
  }
  meta.status = "CLOSED";
  meta.closed_at = now;
  const updated = serializeRecord(meta, body);
  writeFileSync(incidentPath, updated);
  return { meta, alreadyClosed: false, record: updated };
}

export function validateIncidentRecord(text, { now = new Date().toISOString().replace(/\.\d{3}Z$/, "Z"), incidentsDir } = {}) {
  const violations = [];
  let parsed;
  try {
    parsed = parseFrontMatter(text);
  } catch (error) {
    return [error.message];
  }
  const { meta, body } = parsed;
  for (const key of REQUIRED_META) {
    if (!meta[key] || !String(meta[key]).trim()) {
      violations.push(`incident is missing required field ${key}`);
    }
  }
  if (meta.id && !/^INC-\d{4}-\d{3}$/.test(meta.id)) {
    violations.push(`incident id ${meta.id} must match INC-YYYY-NNN`);
  }
  if (meta.status && !STATUSES.includes(meta.status)) {
    violations.push(`incident ${meta.id} has invalid status ${meta.status}`);
  }
  if (meta.severity && !SEVERITIES.includes(meta.severity)) {
    violations.push(`incident ${meta.id} has invalid severity ${meta.severity}`);
  }
  if (meta.classification && !CLASSIFICATIONS.includes(meta.classification)) {
    violations.push(`incident ${meta.id} has invalid classification ${meta.classification}`);
  }
  if (!meta.owner || !meta.owner.trim()) {
    violations.push(`incident ${meta.id} has no owner`);
  }
  for (const field of ["opened_at", "response_due", "resolution_due", "closed_at"]) {
    if (meta[field] && !isValidUtc(meta[field])) {
      violations.push(`incident ${meta.id} field ${field} must be a UTC ISO-8601 timestamp`);
    }
  }
  if (meta.opened_at && meta.response_due && meta.response_due <= meta.opened_at) {
    violations.push(`incident ${meta.id} response due date must be after opened_at`);
  }
  if (meta.opened_at && meta.resolution_due && meta.resolution_due <= meta.opened_at) {
    violations.push(`incident ${meta.id} resolution due date must be after opened_at`);
  }
  const active = ["OPEN", "ACKNOWLEDGED"].includes(meta.status);
  if (active) {
    for (const field of ["owner", "response_due", "resolution_due"]) {
      if (!meta[field] || !String(meta[field]).trim()) {
        violations.push(`open incident ${meta.id} is missing ${field}`);
      }
    }
  }
  if (["SEV1", "SEV2"].includes(meta.severity)) {
    if (!meta.postmortem_due) {
      violations.push(`incident ${meta.id} (${meta.severity}) is missing postmortem_due`);
    } else if (!isValidUtc(meta.postmortem_due)) {
      violations.push(`incident ${meta.id} postmortem_due must be a UTC ISO-8601 timestamp`);
    } else if (active && now > meta.postmortem_due && !meta.postmortem) {
      violations.push(`overdue postmortem for ${meta.id}: due ${meta.postmortem_due} and now ${now}`);
    }
  }
  const timeline = parseTimeline(body);
  if (timeline.some((event) => event.invalid)) {
    violations.push(`incident ${meta.id} timeline contains an invalid event line`);
  }
  if (timeline.length === 0) {
    violations.push(`incident ${meta.id} has no timeline events`);
  }
  for (const event of timeline.filter((entry) => !entry.invalid)) {
    if (!isValidUtc(event.at)) {
      violations.push(`incident ${meta.id} timeline event has an invalid timestamp ${event.at}`);
    }
  }
  if (meta.postmortem) {
    const postmortemPath = incidentsDir
      ? resolve(incidentsDir, meta.postmortem)
      : resolve(meta.postmortem);
    if (!existsSync(postmortemPath)) {
      violations.push(`incident ${meta.id} postmortem file does not exist: ${meta.postmortem}`);
    } else {
      violations.push(...validatePostmortem(readFileSync(postmortemPath, "utf8")));
    }
  }
  if (meta.status === "CLOSED" && ["SEV1", "SEV2"].includes(meta.severity) && !meta.postmortem) {
    violations.push(`closed ${meta.severity} incident ${meta.id} has no postmortem`);
  }
  if (meta.status === "CLOSED" && !meta.closed_at) {
    violations.push(`closed incident ${meta.id} is missing closed_at`);
  }
  if (containsCredentialPattern(text)) {
    violations.push(`incident ${meta.id} contains a credential pattern`);
  }
  if (containsPersonalContact(text)) {
    violations.push(`incident ${meta.id} contains personal contact data`);
  }
  if (containsCredentialPattern(meta.owner ?? "") || containsPersonalContact(meta.owner ?? "")) {
    violations.push(`incident ${meta.id} owner must be a role alias without personal contact data`);
  }
  return violations;
}

export function checkIncidents({
  root = ".",
  now = new Date().toISOString().replace(/\.\d{3}Z$/, "Z"),
  templatePath,
  incidentsDir,
} = {}) {
  const dir = incidentsDir ? resolve(incidentsDir) : resolve(root, "docs/incidents");
  const template = templatePath ? resolve(templatePath) : join(dir, "TEMPLATE.md");
  const violations = [];
  if (!existsSync(template)) {
    violations.push(`incident template link is dead: ${template}`);
  }
  const postmortemTemplate = join(dir, "POSTMORTEM_TEMPLATE.md");
  if (!existsSync(postmortemTemplate)) {
    violations.push(`postmortem template link is dead: ${postmortemTemplate}`);
  }
  const readme = join(dir, "README.md");
  if (!existsSync(readme)) {
    violations.push("incident README is missing");
  } else {
    const readmeText = readFileSync(readme, "utf8");
    if (!readmeText.includes("](TEMPLATE.md)")) {
      violations.push("incident README is missing the TEMPLATE.md link");
    }
    if (!readmeText.includes("](POSTMORTEM_TEMPLATE.md)")) {
      violations.push("incident README is missing the POSTMORTEM_TEMPLATE.md link");
    }
    if (!readmeText.includes("#630")) {
      violations.push("incident README must cross-link the product incident model issue #630");
    }
  }
  if (existsSync(template) && containsCredentialPattern(readFileSync(template, "utf8"))) {
    violations.push("incident template contains a credential pattern");
  }
  if (existsSync(postmortemTemplate) && containsCredentialPattern(readFileSync(postmortemTemplate, "utf8"))) {
    violations.push("postmortem template contains a credential pattern");
  }
  const files = listIncidentFiles(dir);
  for (const file of files) {
    const id = basename(file).replace(/\.md$/, "");
    const text = readFileSync(file, "utf8");
    if (!text.includes(`id: ${id}`)) {
      violations.push(`${id}: file name does not match front matter id`);
    }
    violations.push(...validateIncidentRecord(text, { now, incidentsDir: dir }));
    const { meta } = parseFrontMatter(text);
    if (meta.postmortem && !containsCredentialPattern(meta.postmortem) && !existsSync(resolve(dir, meta.postmortem))) {
      violations.push(`${id}: postmortem link is dead: ${meta.postmortem}`);
    }
  }
  return { records: files.length, violations };
}
