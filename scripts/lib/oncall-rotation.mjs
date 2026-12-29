// On-call rotation, paging routing and handover reminder validation (issue #662).
// Pure functions shared by the CLI validator, the handover reminder job and the tests.

const DATE = /^\d{4}-\d{2}-\d{2}$/;
const EMAIL = /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/;
const PHONE = /\+?\d[\d ().-]{7,}\d/;
const ISO_LIKE = /^\d{4}-\d{2}-\d{2}(?:T\d{2}:\d{2}:\d{2}(?:\.\d+)?Z)?$/;
const CHANNEL = /^#[a-z0-9-]+$/;

export function parseUtcDate(value, label = "date") {
  if (typeof value !== "string" || !DATE.test(value)) {
    throw new Error(`${label} must be a YYYY-MM-DD date (got ${JSON.stringify(value)})`);
  }
  const [year, month, day] = value.split("-").map(Number);
  const date = new Date(Date.UTC(year, month - 1, day));
  if (
    date.getUTCFullYear() !== year ||
    date.getUTCMonth() !== month - 1 ||
    date.getUTCDate() !== day
  ) {
    throw new Error(`${label} is not a valid calendar date: ${value}`);
  }
  return date;
}

export function formatUtcDate(date) {
  return date.toISOString().slice(0, 10);
}

export function addDays(dateIso, days) {
  const date = parseUtcDate(dateIso);
  date.setUTCDate(date.getUTCDate() + days);
  return formatUtcDate(date);
}

export function isMonday(dateIso) {
  return parseUtcDate(dateIso).getUTCDay() === 1;
}

export function mondayOfUtc(dateIso) {
  const date = parseUtcDate(dateIso);
  const offset = (date.getUTCDay() + 6) % 7;
  date.setUTCDate(date.getUTCDate() - offset);
  return formatUtcDate(date);
}

/** True when a string looks like an email address or a phone number literal. */
export function containsPersonalContactLiteral(value) {
  if (typeof value !== "string") {
    return false;
  }
  if (EMAIL.test(value)) {
    return true;
  }
  const trimmed = value.trim();
  if (ISO_LIKE.test(trimmed)) {
    return false;
  }
  const match = trimmed.match(PHONE);
  if (!match) {
    return false;
  }
  const digits = match[0].replace(/\D/g, "");
  return digits.length >= 9;
}

function walkStrings(value, visit, path = "$") {
  if (typeof value === "string") {
    visit(value, path);
    return;
  }
  if (Array.isArray(value)) {
    value.forEach((entry, index) => walkStrings(entry, visit, `${path}[${index}]`));
    return;
  }
  if (value && typeof value === "object") {
    for (const [key, entry] of Object.entries(value)) {
      walkStrings(entry, visit, `${path}.${key}`);
    }
  }
}

/** Extracts `{name, severity, service}` entries from the flat Prometheus alert rule file. */
export function parseAlertRules(yamlText) {
  const blocks = String(yamlText)
    .split(/\n(?=\s+- alert: )/)
    .filter((block) => block.includes("- alert: "));
  return blocks.map((block) => {
    const name = block.match(/- alert: (\S+)/)?.[1] ?? "";
    const severity = block.match(/\n\s+severity: (\S+)/)?.[1] ?? "";
    const service = block.match(/\n\s+service: (\S+)/)?.[1] ?? "";
    return { name, severity, service };
  });
}

function matchesRoute(route, alert) {
  for (const [key, expected] of Object.entries(route.matchers ?? {})) {
    if (alert[key] !== expected) {
      return false;
    }
  }
  return true;
}

function validateContacts(config, violations) {
  const contacts = config.contacts ?? {};
  const destinations = config.destinations ?? {};
  for (const [id, contact] of Object.entries(contacts)) {
    if (!id || !/^[a-z0-9-]+$/.test(id)) {
      violations.push(`contact id ${JSON.stringify(id)} must use lowercase letters, digits and dashes`);
    }
    if (!contact || typeof contact !== "object") {
      violations.push(`contact ${id} must be an object`);
      continue;
    }
    if (!contact.role || !String(contact.role).trim()) {
      violations.push(`contact ${id} has an empty role`);
    }
    if (!contact.destination || !destinations[contact.destination]) {
      violations.push(`contact ${id} references unknown destination ${contact.destination}`);
    }
    if (!contact.channel || !CHANNEL.test(contact.channel)) {
      violations.push(`contact ${id} must reference a #channel alias`);
    }
    if (!contact.handover_note || !String(contact.handover_note).trim()) {
      violations.push(`contact ${id} has an empty handover note`);
    }
  }
  for (const [id, destination] of Object.entries(destinations)) {
    if (!destination || !["paging", "channel"].includes(destination.type)) {
      violations.push(`destination ${id} must be type paging or channel`);
      continue;
    }
    if (!destination.channel || !CHANNEL.test(destination.channel)) {
      violations.push(`destination ${id} must reference a #channel alias`);
    }
    if (destination.type === "paging" && !destination.provider) {
      violations.push(`paging destination ${id} must name its provider`);
    }
  }
}

function validateSchedule(config, violations) {
  const rotation = config.rotation ?? {};
  const schedule = Array.isArray(config.schedule) ? config.schedule : [];
  if (rotation.timezone !== "UTC") {
    violations.push("rotation.timezone must be UTC");
  }
  if (rotation.week_start_day !== "Monday") {
    violations.push("rotation.week_start_day must be Monday");
  }
  if (!/^[0-2]\d:[0-5]\d$/.test(String(rotation.handover_time_utc ?? ""))) {
    violations.push("rotation.handover_time_utc must be HH:MM");
  }
  if (!Number.isInteger(rotation.weeks) || rotation.weeks < 1) {
    violations.push("rotation.weeks must be a positive integer");
  }
  if (!config.owner || !String(config.owner).trim()) {
    violations.push("config owner is required");
  }
  if (!rotation.window_start || !DATE.test(rotation.window_start)) {
    violations.push("rotation.window_start must be a YYYY-MM-DD date");
  } else if (!isMonday(rotation.window_start)) {
    violations.push("rotation.window_start must be a Monday");
  }
  if (schedule.length === 0) {
    violations.push("schedule must contain at least one week");
    return;
  }
  if (Number.isInteger(rotation.weeks) && schedule.length !== rotation.weeks) {
    violations.push(`schedule has ${schedule.length} weeks but rotation.weeks is ${rotation.weeks}`);
  }
  const contacts = config.contacts ?? {};
  const seen = new Set();
  let previous = null;
  for (const [index, entry] of schedule.entries()) {
    if (!entry || typeof entry !== "object") {
      violations.push(`schedule entry ${index} must be an object`);
      continue;
    }
    if (!entry.week_start || !DATE.test(entry.week_start)) {
      violations.push(`schedule entry ${index} has an invalid week_start`);
      continue;
    }
    if (!isMonday(entry.week_start)) {
      violations.push(`schedule week ${entry.week_start} does not start on Monday`);
    }
    if (seen.has(entry.week_start)) {
      violations.push(`overlap: schedule week ${entry.week_start} is assigned more than once`);
    }
    seen.add(entry.week_start);
    if (index === 0 && rotation.window_start && entry.week_start !== rotation.window_start) {
      violations.push(
        `gap: first schedule week ${entry.week_start} does not match rotation.window_start ${rotation.window_start}`,
      );
    }
    if (previous) {
      const expected = addDays(previous, 7);
      if (entry.week_start > expected) {
        violations.push(`gap: no on-call assignment between ${previous} and ${entry.week_start}`);
      } else if (entry.week_start < expected) {
        violations.push(`overlap: schedule weeks ${previous} and ${entry.week_start} overlap`);
      }
    }
    previous = entry.week_start;
    for (const field of ["primary", "secondary"]) {
      const contactId = entry[field];
      if (!contactId || !String(contactId).trim()) {
        violations.push(`week ${entry.week_start} has no ${field} on-call contact`);
      } else if (!contacts[contactId]) {
        violations.push(`week ${entry.week_start} references deleted or unknown ${field} contact ${contactId}`);
      }
    }
    if (entry.primary && entry.secondary && entry.primary === entry.secondary) {
      violations.push(`week ${entry.week_start} assigns the same contact as primary and secondary`);
    }
  }
  if (
    rotation.window_start &&
    previous &&
    DATE.test(rotation.window_start) &&
    Number.isInteger(rotation.weeks) &&
    rotation.weeks > 0
  ) {
    const expectedLast = addDays(rotation.window_start, (rotation.weeks - 1) * 7);
    if (previous !== expectedLast) {
      violations.push(`schedule ends at ${previous} but the rotation window ends at ${expectedLast}`);
    }
  }
}

function validateEscalation(config, violations) {
  const escalation = config.escalation ?? {};
  const contacts = config.contacts ?? {};
  if (!escalation.owner || !String(escalation.owner).trim()) {
    violations.push("escalation.owner is required");
  }
  const paths = escalation.paths ?? {};
  for (const severity of ["sev1", "sev2", "sev3"]) {
    const path = paths[severity];
    if (!Array.isArray(path) || path.length === 0) {
      violations.push(`escalation path ${severity} is empty`);
      continue;
    }
    for (const contact of path) {
      if (!["primary", "secondary"].includes(contact) && !contacts[contact]) {
        violations.push(`escalation path ${severity} references unknown contact ${contact}`);
      }
    }
  }
  const sev1 = Array.isArray(paths.sev1) ? paths.sev1 : [];
  if (!sev1.includes("engineering-lead")) {
    violations.push("escalation path sev1 must include the engineering-lead contact");
  }
  if (!sev1.includes("security-owner")) {
    violations.push("escalation path sev1 must include the security-owner contact");
  }
  const sev2 = Array.isArray(paths.sev2) ? paths.sev2 : [];
  if (!sev2.includes("engineering-lead")) {
    violations.push("escalation path sev2 must include the engineering-lead contact");
  }
  if (typeof escalation.employee_handover_required === "boolean" && !escalation.employee_handover_required) {
    violations.push("escalation handover checklist must be required");
  }
}

function validateRoutes(config, alertRulesText, violations) {
  const destinations = config.destinations ?? {};
  const routes = Array.isArray(config.alert_routes) ? config.alert_routes : [];
  if (routes.length === 0) {
    violations.push("alert_routes must declare at least one route");
  }
  for (const route of routes) {
    if (!route.name) {
      violations.push("alert route is missing a name");
    }
    if (!route.destination || !destinations[route.destination]) {
      violations.push(`alert route ${route.name} references unknown destination ${route.destination}`);
    } else if (destinations[route.destination].type !== "paging") {
      violations.push(`alert route ${route.name} destination ${route.destination} must be a paging destination`);
    }
    if (!route.fallback || !destinations[route.fallback]) {
      violations.push(`alert route ${route.name} references unknown fallback destination ${route.fallback}`);
    }
    if (route.escalation_destination && !destinations[route.escalation_destination]) {
      violations.push(
        `alert route ${route.name} references unknown escalation destination ${route.escalation_destination}`,
      );
    }
    if (!route.matchers || Object.keys(route.matchers).length === 0) {
      violations.push(`alert route ${route.name} must declare match matchers`);
    }
  }
  const alerts = parseAlertRules(alertRulesText);
  const criticalAlerts = alerts.filter((alert) => alert.severity === "critical");
  if (criticalAlerts.length === 0) {
    violations.push("no critical alerts found in the alert rule file");
  }
  for (const severity of [...new Set(alerts.map((alert) => alert.severity).filter(Boolean))]) {
    const matched = alerts.filter((alert) => alert.severity === severity);
    for (const alert of matched) {
      const matches = routes.filter((route) => matchesRoute(route, alert));
      if (matches.length === 0) {
        violations.push(`${severity} alert ${alert.name} has no route`);
      }
      if (severity === "critical") {
        const paging = matches.some(
          (route) => destinations[route.destination]?.type === "paging",
        );
        if (matches.length > 0 && !paging) {
          violations.push(`critical alert ${alert.name} has no paging route`);
        }
      }
    }
  }
}

function validateProvider(config, alertmanagerText, violations) {
  const provider = config.paging_provider ?? {};
  for (const field of ["name", "config_file", "webhook_secret_ref", "fallback_channel"]) {
    if (!provider[field] || !String(provider[field]).trim()) {
      violations.push(`paging_provider.${field} is required`);
    }
  }
  const testAlert = provider.test_alert ?? {};
  if (!testAlert.alertname || !testAlert.schedule) {
    violations.push("paging_provider.test_alert must name the alert and its schedule");
  }
  if (!Number.isFinite(testAlert.expected_ack_minutes) || testAlert.expected_ack_minutes <= 0) {
    violations.push("paging_provider.test_alert.expected_ack_minutes must be a positive number");
  }
  if (provider.fallback_channel && !CHANNEL.test(provider.fallback_channel)) {
    violations.push("paging_provider.fallback_channel must be a #channel alias");
  }
  const destinations = config.destinations ?? {};
  for (const [id, destination] of Object.entries(destinations)) {
    if (!new RegExp(`- name: ${id.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\b`).test(alertmanagerText)) {
      violations.push(`alertmanager config is missing the ${id} receiver for destination ${id}`);
    }
    if (destination.type === "paging" && !/webhook_configs:/.test(alertmanagerText)) {
      violations.push(`alertmanager config must route ${id} through the paging webhook provider`);
    }
  }
  if (!/severity="critical"/.test(alertmanagerText)) {
    violations.push("alertmanager config has no critical severity route");
  }
}

function validateHandover(config, violations) {
  const handover = config.handover ?? {};
  if (handover.day !== "Monday") {
    violations.push("handover.day must be Monday");
  }
  if (!/^[0-2]\d:[0-5]\d$/.test(String(handover.time_utc ?? ""))) {
    violations.push("handover.time_utc must be HH:MM");
  }
  if (!handover.channel || !CHANNEL.test(handover.channel)) {
    violations.push("handover.channel must be a #channel alias");
  }
  const recipients = Array.isArray(handover.recipients) ? handover.recipients : [];
  for (const required of [
    "outgoing-primary",
    "outgoing-secondary",
    "incoming-primary",
    "incoming-secondary",
    "channel",
  ]) {
    if (!recipients.includes(required)) {
      violations.push(`handover.recipients must include ${required}`);
    }
  }
}

/** Validates the rotation config plus routing, provider and runbook parity. */
export function validateRotation(
  config,
  { alertRulesText = "", alertmanagerText = "", runbookText = "" } = {},
) {
  const violations = [];
  if (!config || typeof config !== "object" || Array.isArray(config)) {
    return ["rotation config must be a JSON object"];
  }
  if (config.schema_version !== 1) {
    violations.push("schema_version must be 1");
  }
  validateContacts(config, violations);
  validateSchedule(config, violations);
  validateEscalation(config, violations);
  validateRoutes(config, alertRulesText, violations);
  validateProvider(config, alertmanagerText, violations);
  validateHandover(config, violations);
  walkStrings(config, (value, path) => {
    if (containsPersonalContactLiteral(value)) {
      violations.push(`personal contact literal (email or phone) is not allowed at ${path}`);
    }
  });
  if (runbookText !== undefined) {
    const section = extractRotationSection(runbookText);
    const expected = renderRotationMarkdown(config).trim();
    if (section === null) {
      violations.push("incident response runbook is missing the oncall-rotation markers");
    } else if (section.trim() !== expected) {
      violations.push("runbook rotation table differs from the rotation config; regenerate it");
    }
  }
  return violations;
}

export function renderRotationTable(config) {
  const lines = [
    "| Week starting (UTC) | Primary | Secondary | Handover note |",
    "|---|---|---|---|",
  ];
  for (const week of config.schedule ?? []) {
    const primary = config.contacts?.[week.primary];
    const secondary = config.contacts?.[week.secondary];
    const note = [primary?.handover_note, secondary?.handover_note].filter(Boolean).join(" ");
    lines.push(
      `| ${week.week_start} | \`${week.primary}\` (${primary?.role ?? "unknown"}) | \`${week.secondary}\` (${secondary?.role ?? "unknown"}) | ${note || "Handover note required"} |`,
    );
  }
  return lines.join("\n");
}

export function renderRotationMarkdown(config) {
  const rotation = config.rotation ?? {};
  const paths = config.escalation?.paths ?? {};
  const testAlert = config.paging_provider?.test_alert ?? {};
  const routes = config.alert_routes ?? [];
  const lines = [
    renderRotationTable(config),
    "",
    `- Configuration owner: ${config.owner ?? "unknown"}; rotation window starts ${rotation.window_start ?? "unknown"} (${rotation.weeks ?? "?"} weeks, ${rotation.timezone ?? "UTC"}).`,
    `- Handover: every ${config.handover?.day ?? "Monday"} at ${config.handover?.time_utc ?? "09:00"} UTC; reminder job runs at \`${config.handover?.reminder_cron ?? "0 0 * * 1"}\` and notifies outgoing primary and secondary, incoming primary and secondary, and the ${config.handover?.channel ?? "on-call channel"}.`,
    `- Escalation (Sev1): ${(paths.sev1 ?? []).join(" -> ")}. Sev2: ${(paths.sev2 ?? []).join(" -> ")}.`,
    `- Paging provider: \`${config.paging_provider?.name ?? "unknown"}\` configured in \`${config.paging_provider?.config_file ?? "unknown"}\`; webhook secret ref \`${config.paging_provider?.webhook_secret_ref ?? "unknown"}\`; fallback channel ${config.paging_provider?.fallback_channel ?? "unknown"}.`,
    `- Paging test: \`${testAlert.alertname ?? "unknown"}\` on schedule \`${testAlert.schedule ?? "unknown"}\`; confirm acknowledgement within ${testAlert.expected_ack_minutes ?? "?"} minutes.`,
    "",
    "| Route | Matchers | Paging destination | Escalation | Fallback |",
    "|---|---|---|---|---|",
    ...routes.map((route) => {
      const matchers = Object.entries(route.matchers ?? {})
        .map(([key, value]) => `${key}=${value}`)
        .join(", ");
      return `| ${route.name} | ${matchers} | \`${route.destination}\` | ${route.escalation_destination ? `\`${route.escalation_destination}\`` : "none"} | \`${route.fallback}\` |`;
    }),
  ];
  return lines.join("\n");
}

export function extractRotationSection(runbookText) {
  const match = String(runbookText).match(
    /<!-- oncall-rotation:start -->\r?\n([\s\S]*?)\r?\n<!-- oncall-rotation:end -->/,
  );
  return match ? match[1] : null;
}

export function replaceRotationSection(runbookText, config) {
  const block = `<!-- oncall-rotation:start -->\n${renderRotationMarkdown(config)}\n<!-- oncall-rotation:end -->`;
  if (!/<!-- oncall-rotation:start -->[\s\S]*?<!-- oncall-rotation:end -->/.test(runbookText)) {
    throw new Error("runbook is missing the oncall-rotation markers");
  }
  return runbookText.replace(
    /<!-- oncall-rotation:start -->[\s\S]*?<!-- oncall-rotation:end -->/,
    block,
  );
}

/** Posts the handover reminder to the configured channel webhook. */
export async function sendHandoverReminder(reminder, { webhookUrl, fetchImpl = fetch } = {}) {
  if (!webhookUrl) {
    throw new Error("ONCALL_REMINDER_WEBHOOK_URL is required to post the handover reminder");
  }
  const response = await fetchImpl(webhookUrl, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(reminder),
  });
  if (!response || !response.ok) {
    throw new Error(`handover reminder webhook rejected the message with HTTP ${response?.status ?? "unknown"}`);
  }
  return { posted: true, status: response.status ?? 200, recipients: reminder.recipients };
}

/** Builds the handover reminder for the handover date (Monday 09:00 UTC by default). */
export function buildHandoverReminder(config, dateIso) {
  const monday = mondayOfUtc(dateIso);
  const schedule = config.schedule ?? [];
  const incoming = schedule.find((week) => week.week_start === monday);
  const outgoingStart = addDays(monday, -7);
  const outgoing = schedule.find((week) => week.week_start === outgoingStart);
  if (!incoming) {
    throw new Error(`no incoming on-call week starts at ${monday}`);
  }
  if (!outgoing) {
    throw new Error(`no outgoing on-call week starts at ${outgoingStart}`);
  }
  const contacts = config.contacts ?? {};
  const channel = config.handover?.channel ?? contacts[incoming.primary]?.channel;
  const outgoingPrimary = contacts[outgoing.primary];
  const outgoingSecondary = contacts[outgoing.secondary];
  const incomingPrimary = contacts[incoming.primary];
  const incomingSecondary = contacts[incoming.secondary];
  if (!outgoingPrimary || !outgoingSecondary || !incomingPrimary || !incomingSecondary) {
    throw new Error("handover reminder requires outgoing and incoming primary and secondary contacts");
  }
  const recipients = [
    outgoing.primary,
    outgoing.secondary,
    incoming.primary,
    incoming.secondary,
    channel,
  ];
  const subject = `On-call handover ${incoming.week_start}: ${outgoing.primary}/${outgoing.secondary} -> ${incoming.primary}/${incoming.secondary}`;
  const body = [
    `On-call handover for the week starting ${incoming.week_start} (${config.rotation?.timezone ?? "UTC"}).`,
    `Outgoing: primary ${outgoing.primary} (${outgoingPrimary.role}), secondary ${outgoing.secondary} (${outgoingSecondary.role}).`,
    `Incoming: primary ${incoming.primary} (${incomingPrimary.role}), secondary ${incoming.secondary} (${incomingSecondary.role}).`,
    `Handover channel: ${channel} at ${config.handover?.time_utc ?? "09:00"} UTC.`,
    `Outgoing note: ${outgoingPrimary.handover_note}`,
    `Incoming note: ${incomingPrimary.handover_note}`,
    `Run the paging test after handover: ${config.paging_provider?.test_alert?.alertname ?? "AwapPagingTest"}.`,
  ].join("\n");
  return {
    week_start: incoming.week_start,
    outgoing_week_start: outgoing.week_start,
    channel,
    recipients,
    outgoing: { primary: outgoing.primary, secondary: outgoing.secondary },
    incoming: { primary: incoming.primary, secondary: incoming.secondary },
    subject,
    body,
  };
}
