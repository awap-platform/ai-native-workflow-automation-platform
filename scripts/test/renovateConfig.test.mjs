// Renovate configuration validation (issue 736).
//
// The Dependency Dashboard triage relies on renovate.json being valid, every held line carrying a
// description that matches a COMPATIBILITY.md held-lines row, major and security-sensitive updates
// never automerged, and security updates ranked through the isVulnerabilityAlert package rule.

import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const CONFIG_PATH = resolve(ROOT, "renovate.json");
const COMPATIBILITY_PATH = resolve(ROOT, "COMPATIBILITY.md");

export const KNOWN_HOLDS = {
  "org.springframework.boot:spring-boot-starter-parent": { marker: "Spring Boot", range: "<4.2.0" },
  "org.springdoc:springdoc-openapi-starter-webmvc-ui": { marker: "springdoc", range: "<3.2.0" },
  "org.apache.avro:avro": { marker: "org.apache.avro:avro", range: "<1.12.0" },
  "org.apache.avro:avro-maven-plugin": { marker: "org.apache.avro:avro", range: "<1.12.0" },
  next: { marker: "Next.js", range: "<16.5.0" },
  "eslint-config-next": { marker: "Next.js", range: "<16.5.0" },
  "@axe-core/playwright": { marker: "@axe-core/playwright", range: "<4.14.0" },
  "typescript-6": { marker: "typescript-6", range: "<7.0.0" },
  "io.minio:minio": { marker: "io.minio:minio", range: "<9.0.0" },
  "org.springframework.cloud:spring-cloud-dependencies": { marker: "spring-cloud", range: "<2026" },
  postgres: { marker: "postgres", range: "<17" },
  redis: { marker: "redis", range: "<8" },
  "confluentinc/cp-kafka": { marker: "Kafka", range: "<8" },
  "confluentinc/cp-schema-registry": { marker: "Kafka", range: "<8" },
  "opensearchproject/opensearch": { marker: "OpenSearch", range: "<3" },
  "@playwright/test": { marker: "@playwright/test", range: "<1.66.0" },
};
const KNOWN_MANAGERS = new Set([
  "maven",
  "npm",
  "pep621",
  "github-actions",
  "docker",
  "dockerfile",
  "docker-compose",
]);
const SECURITY_SENSITIVE = new Set([
  "next",
  "react",
  "react-dom",
  "org.springframework.boot:spring-boot-starter-parent",
  "org.springframework.cloud:spring-cloud-dependencies",
  "io.minio:minio",
  "postgres",
  "redis",
  "@playwright/test",
]);
const RANGE = /^(?:<=|>=|<|>|=)?\d+(?:\.(?:\d+|x|X|\*)){0,2}$/;

function ruleTargets(rule) {
  return [...(rule.matchPackageNames ?? []), ...(rule.matchDepNames ?? [])];
}

function ruleId(rule, index) {
  return (
    rule.id ??
    rule.groupName ??
    (rule.matchPackageNames ? rule.matchPackageNames.join(", ") : undefined) ??
    (rule.matchDepNames ? rule.matchDepNames.join(", ") : undefined) ??
    rule.description ??
    `rule-${index}`
  );
}

/** Parses the Held dependency lines table of COMPATIBILITY.md into its first cells. */
export function parseHeldLines(compatibility) {
  const lines = String(compatibility ?? "").split(/\r?\n/);
  const rows = [];
  let inSection = false;
  for (const line of lines) {
    if (/^##\s+Held dependency lines\b/i.test(line)) {
      inSection = true;
      continue;
    }
    if (!inSection) {
      continue;
    }
    if (/^##\s/.test(line)) {
      break;
    }
    if (!line.trim().startsWith("|")) {
      continue;
    }
    const firstCell = line.trim().split("|")[1]?.trim() ?? "";
    if (firstCell && !/^-+$/.test(firstCell) && !/^Line held$/i.test(firstCell)) {
      rows.push(firstCell);
    }
  }
  return rows;
}

/** Validates a parsed Renovate config. */
export function checkRenovateConfig(config, { compatibility = "" } = {}) {
  const violations = [];
  if (!config || typeof config !== "object" || Array.isArray(config)) {
    return ["renovate.json: configuration must be a JSON object"];
  }
  if (!Array.isArray(config.extends) || !config.extends.includes("config:recommended")) {
    violations.push('renovate.json: extends must include "config:recommended"');
  }
  if (config.dependencyDashboard?.enabled !== true) {
    violations.push("renovate.json: dependencyDashboard.enabled must stay true");
  }
  if (config.recreateWhen !== "never") {
    violations.push('renovate.json: recreateWhen must stay "never"');
  }
  if (!(Number(config.prConcurrentLimit) > 0) || !(Number(config.prHourlyLimit) > 0)) {
    violations.push("renovate.json: prConcurrentLimit and prHourlyLimit must be positive numbers");
  }
  if (typeof config.minimumReleaseAge !== "string" || config.minimumReleaseAge.trim() === "") {
    violations.push("renovate.json: minimumReleaseAge must be set");
  }
  if (typeof config.timezone !== "string" || config.timezone.trim() === "") {
    violations.push("renovate.json: timezone must be set");
  }
  if (config.automerge === true || config.automergeType === "branch") {
    violations.push("renovate.json: global automerge must stay disabled");
  }
  if (config.lockFileMaintenance?.enabled === true) {
    const schedule = config.lockFileMaintenance.schedule;
    if (!Array.isArray(schedule) || schedule.length === 0 || schedule.some((item) => typeof item !== "string" || item.trim() === "")) {
      violations.push("renovate.json: lockFileMaintenance is enabled without a schedule");
    }
  }
  if (!Array.isArray(config.ignoreDeps) || !config.ignoreDeps.includes("typescript")) {
    violations.push('renovate.json: ignoreDeps must keep "typescript" (the TypeScript 7 pin is separate)');
  }

  if (!Array.isArray(config.customManagers) || config.customManagers.length === 0) {
    violations.push("renovate.json: customManagers must not be empty");
  } else {
    for (const [index, manager] of config.customManagers.entries()) {
      const label = `customManagers[${index}]`;
      if (!["regex", "jsonata"].includes(manager.customType)) {
        violations.push(`renovate.json: ${label} has unsupported customType "${manager.customType}"`);
      }
      if (typeof manager.description !== "string" || manager.description.trim() === "") {
        violations.push(`renovate.json: ${label} must carry a description`);
      }
      if (Object.hasOwn(manager, "fileMatch")) {
        violations.push(`renovate.json: ${label} must use managerFilePatterns instead of deprecated fileMatch`);
      }
      const patterns = manager.managerFilePatterns;
      if (!Array.isArray(patterns) || patterns.length === 0) {
        violations.push(`renovate.json: ${label} needs managerFilePatterns`);
      } else {
        for (const pattern of patterns) {
          if (typeof pattern !== "string" || pattern.length < 3 || !pattern.startsWith("/") || pattern.lastIndexOf("/") < 1) {
            violations.push(`renovate.json: ${label} has an invalid managerFilePatterns entry "${String(pattern)}"`);
          }
        }
      }
    }
  }

  const alerts = config.vulnerabilityAlerts;
  if (alerts?.enabled !== true) {
    violations.push("renovate.json: vulnerabilityAlerts.enabled must stay true");
  }
  if (!Array.isArray(alerts?.labels) || !alerts.labels.includes("security")) {
    violations.push('renovate.json: vulnerabilityAlerts.labels must include "security"');
  }
  if (Object.hasOwn(alerts ?? {}, "prPriority")) {
    violations.push("renovate.json: prPriority belongs in the isVulnerabilityAlert packageRule, not vulnerabilityAlerts");
  }
  if (alerts?.automerge === true) {
    violations.push("renovate.json: vulnerability alerts must not automerge");
  }

  if (!Array.isArray(config.packageRules) || config.packageRules.length === 0) {
    violations.push("renovate.json: packageRules must not be empty");
    return violations;
  }
  const seenIds = new Set();
  let hasVulnerabilityRule = false;
  for (const [index, rule] of config.packageRules.entries()) {
    const id = ruleId(rule, index);
    if (rule.id === undefined && rule.groupName === undefined && !rule.matchPackageNames && !rule.matchDepNames && !rule.description) {
      violations.push(`renovate.json: packageRules[${index}] needs an id, groupName, package selector or description`);
    }
    if (seenIds.has(id)) {
      violations.push(`renovate.json: duplicate package rule id "${id}"`);
    }
    seenIds.add(id);

    for (const manager of rule.matchManagers ?? []) {
      if (!KNOWN_MANAGERS.has(manager)) {
        violations.push(`renovate.json: package rule "${id}" uses unknown package manager "${manager}"`);
      }
    }
    const updateTypes = rule.matchUpdateTypes ?? [];
    if (rule.automerge === true) {
      const targets = ruleTargets(rule);
      const touchesSensitive = targets.some((target) => SECURITY_SENSITIVE.has(target));
      const touchesAllUpdates = updateTypes.length === 0;
      const touchesMajor = updateTypes.includes("major");
      const touchesBroadManager = (rule.matchManagers ?? []).some((manager) => ["maven", "npm", "pep621"].includes(manager));
      if (touchesMajor || touchesAllUpdates || touchesSensitive || touchesBroadManager) {
        violations.push(`renovate.json: package rule "${id}" must not automerge major or security-sensitive updates`);
      }
    }
    if (updateTypes.includes("major")) {
      if (rule.dependencyDashboardApproval !== true) {
        violations.push(`renovate.json: major update rule "${id}" must require dependencyDashboardApproval`);
      }
    }
    if ((rule.matchJsonata ?? []).includes("isVulnerabilityAlert")) {
      hasVulnerabilityRule = true;
      if (!(Number(rule.prPriority) > 0)) {
        violations.push(`renovate.json: package rule "${id}" must set a positive prPriority`);
      }
    }
    if (Object.hasOwn(rule, "allowedVersions")) {
      if (typeof rule.description !== "string" || rule.description.trim() === "") {
        violations.push(`renovate.json: package rule "${id}" has allowedVersions but no description`);
      }
      if (typeof rule.allowedVersions !== "string" || !RANGE.test(rule.allowedVersions)) {
        violations.push(`renovate.json: package rule "${id}" has invalid allowedVersions range "${String(rule.allowedVersions)}"`);
      }
      const targets = ruleTargets(rule);
      if (targets.length === 0) {
        violations.push(`renovate.json: package rule "${id}" has allowedVersions but names no package`);
      }
      for (const target of targets) {
        const hold = KNOWN_HOLDS[target];
        if (!hold) {
          violations.push(`renovate.json: package rule "${id}" has no known hold entry for "${target}"`);
        } else if (hold.range !== rule.allowedVersions) {
          violations.push(
            `renovate.json: package rule "${id}" allowedVersions "${rule.allowedVersions}" does not match the known hold "${hold.range}"`,
          );
        }
      }
    }
  }
  if (!hasVulnerabilityRule) {
    violations.push('renovate.json: an isVulnerabilityAlert package rule with prPriority is required');
  }

  const heldLines = parseHeldLines(compatibility);
  const checked = new Set();
  for (const hold of Object.values(KNOWN_HOLDS)) {
    const key = `${hold.marker} ${hold.range}`;
    if (checked.has(key)) {
      continue;
    }
    checked.add(key);
    if (!heldLines.some((row) => row.includes(hold.marker) && row.includes(hold.range))) {
      violations.push(`COMPATIBILITY.md has no held-lines row for ${key}`);
    }
  }
  return violations;
}

/** Parses renovate.json text and validates it; malformed JSON is a violation. */
export function checkRenovateConfigText(text, options = {}) {
  let config;
  try {
    config = JSON.parse(String(text ?? ""));
  } catch (error) {
    return [`renovate.json: invalid JSON (${error.message})`];
  }
  return checkRenovateConfig(config, options);
}

const COMMITTED_TEXT = readFileSync(CONFIG_PATH, "utf8");
const COMPATIBILITY = readFileSync(COMPATIBILITY_PATH, "utf8");
const COMMITTED = JSON.parse(COMMITTED_TEXT);

function mutate(mutator) {
  const config = structuredClone(COMMITTED);
  mutator(config);
  return checkRenovateConfig(config, { compatibility: COMPATIBILITY });
}

test("renovateConfig.test.mjs accepts the committed renovate.json", () => {
  assert.deepEqual(checkRenovateConfigText(COMMITTED_TEXT, { compatibility: COMPATIBILITY }), []);
  assert.equal(COMMITTED.customManagers[0].managerFilePatterns[0], "/^frontend/Dockerfile$/");
  assert.equal(Object.hasOwn(COMMITTED.customManagers[0], "fileMatch"), false);
  const allowed = COMMITTED.packageRules.filter((rule) => rule.allowedVersions !== undefined);
  assert.ok(allowed.length >= 12);
  for (const rule of allowed) {
    assert.ok(rule.description.trim().length > 10);
    for (const target of ruleTargets(rule)) {
      assert.ok(KNOWN_HOLDS[target], `missing known hold for ${target}`);
    }
  }
  assert.ok(parseHeldLines(COMPATIBILITY).some((row) => row.includes("org.apache.avro:avro")));
});

test("renovateConfig.test.mjs rejects a missing allowedVersions description and invalid range", () => {
  const noDescription = mutate((config) => {
    delete config.packageRules.find((rule) => rule.allowedVersions === "<4.2.0").description;
  });
  assert.ok(
    noDescription.includes(
      'renovate.json: package rule "org.springframework.boot:spring-boot-starter-parent" has allowedVersions but no description',
    ),
    noDescription.join("\n"),
  );
  const badRange = mutate((config) => {
    config.packageRules.find((rule) => rule.allowedVersions === "<4.2.0").allowedVersions = "latest";
  });
  assert.ok(
    badRange.includes(
      'renovate.json: package rule "org.springframework.boot:spring-boot-starter-parent" has invalid allowedVersions range "latest"',
    ),
    badRange.join("\n"),
  );
  const unknownHold = mutate((config) => {
    config.packageRules.find((rule) => rule.allowedVersions === "<9.0.0").matchPackageNames = [
      "io.minio:minio-new",
    ];
  });
  assert.ok(
    unknownHold.includes(
      'renovate.json: package rule "io.minio:minio-new" has no known hold entry for "io.minio:minio-new"',
    ),
    unknownHold.join("\n"),
  );
  const driftedHold = mutate((config) => {
    config.packageRules.find((rule) => rule.allowedVersions === "<16.5.0").allowedVersions = "<16.4.0";
  });
  assert.ok(
    driftedHold.includes(
      'renovate.json: package rule "next, eslint-config-next" allowedVersions "<16.4.0" does not match the known hold "<16.5.0"',
    ),
    driftedHold.join("\n"),
  );
});

test("renovateConfig.test.mjs rejects duplicate rule ids, malformed JSON and missing schedule", () => {
  const duplicate = mutate((config) => {
    const rule = structuredClone(
      config.packageRules.find((candidate) => candidate.allowedVersions === "<4.2.0"),
    );
    config.packageRules.push(rule);
  });
  assert.ok(
    duplicate.includes(
      'renovate.json: duplicate package rule id "org.springframework.boot:spring-boot-starter-parent"',
    ),
    duplicate.join("\n"),
  );
  const malformed = checkRenovateConfigText("{broken", { compatibility: COMPATIBILITY });
  assert.equal(malformed.length, 1);
  assert.match(malformed[0], /^renovate\.json: invalid JSON \(/);
  const noSchedule = mutate((config) => {
    delete config.lockFileMaintenance.schedule;
  });
  assert.deepEqual(noSchedule, [
    "renovate.json: lockFileMaintenance is enabled without a schedule",
  ]);
  assert.deepEqual(checkRenovateConfigText("[]"), [
    "renovate.json: configuration must be a JSON object",
  ]);
});

test("renovateConfig.test.mjs rejects automerge for major, sensitive and broad rules", () => {
  const major = mutate((config) => {
    config.packageRules.find((rule) => (rule.matchUpdateTypes ?? []).includes("major")).automerge = true;
  });
  assert.ok(
    major.some((violation) => violation.includes("must not automerge major or security-sensitive updates")),
    major.join("\n"),
  );
  const sensitive = mutate((config) => {
    config.packageRules.push({
      description: "auto bump next",
      matchPackageNames: ["next"],
      automerge: true,
    });
  });
  assert.ok(
    sensitive.some((violation) => violation.includes('package rule "next" must not automerge major or security-sensitive updates')),
    sensitive.join("\n"),
  );
  const global = mutate((config) => {
    config.automerge = true;
  });
  assert.ok(global.includes("renovate.json: global automerge must stay disabled"), global.join("\n"));
  const majorWithoutApproval = mutate((config) => {
    const rule = config.packageRules.find((candidate) => (candidate.matchUpdateTypes ?? []).includes("major"));
    delete rule.dependencyDashboardApproval;
  });
  assert.ok(
    majorWithoutApproval.some((violation) =>
      violation.includes("must require dependencyDashboardApproval"),
    ),
    majorWithoutApproval.join("\n"),
  );
});

test("renovateConfig.test.mjs rejects an unsupported package manager and alert config drift", () => {
  const unknownManager = mutate((config) => {
    config.packageRules.find((rule) => rule.matchManagers?.includes("maven")).matchManagers = [
      "maveny",
    ];
  });
  assert.ok(
    unknownManager.includes('renovate.json: package rule "backend-maven" uses unknown package manager "maveny"'),
    unknownManager.join("\n"),
  );
  const alertPriority = mutate((config) => {
    config.vulnerabilityAlerts.prPriority = 10;
  });
  assert.ok(
    alertPriority.includes(
      "renovate.json: prPriority belongs in the isVulnerabilityAlert packageRule, not vulnerabilityAlerts",
    ),
    alertPriority.join("\n"),
  );
  const deposited = mutate((config) => {
    config.customManagers[0].fileMatch = ["^frontend/Dockerfile$"];
    delete config.customManagers[0].managerFilePatterns;
  });
  assert.ok(
    deposited.some((violation) => violation.includes("managerFilePatterns instead of deprecated fileMatch")),
    deposited.join("\n"),
  );
  assert.ok(
    deposited.some((violation) => violation.includes("needs managerFilePatterns")),
    deposited.join("\n"),
  );
  const empty = checkRenovateConfig({}, { compatibility: COMPATIBILITY });
  assert.ok(empty.some((violation) => violation.includes("packageRules must not be empty")), empty.join("\n"));
  assert.ok(empty.some((violation) => violation.includes("dependencyDashboard.enabled")), empty.join("\n"));
});

test("renovateConfig.test.mjs requires a COMPATIBILITY.md held-lines row for every known hold", () => {
  const withoutAvro = COMPATIBILITY.replace(/^\| `org\.apache\.avro:avro`.*$/m, "");
  const violations = checkRenovateConfig(COMMITTED, { compatibility: withoutAvro });
  assert.deepEqual(violations, [
    "COMPATIBILITY.md has no held-lines row for org.apache.avro:avro <1.12.0",
  ]);
  assert.deepEqual(checkRenovateConfig(COMMITTED, { compatibility: "" }).length >= 10, true);
});
