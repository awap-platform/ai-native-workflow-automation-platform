// Phase 3 documentation consistency checks (issue #665).
// Pure helpers shared by the consistency test so every rule branch has a named test.

export const PHASE3_DOCS = [
  "docs/operations-runbook.md",
  "docs/dr-runbook.md",
  "docs/release-runbook.md",
  "docs/compliance-inventory.md",
  "docs/ui-ux/phase-10-release-readiness.md",
];

export function extractRpoTargets(text) {
  const targets = [];
  const pattern = /RPO[^\n]{0,40}?(?:≤|<=|less than or equal to)\s*(\d+(?:\.\d+)?)\s*(minutes?|mins?|seconds?|secs?|hours?|hrs?|h|days?|d)\b/gi;
  let match;
  while ((match = pattern.exec(String(text))) !== null) {
    const value = Number(match[1]);
    const unit = match[2].toLowerCase();
    let minutes;
    if (unit.startsWith("sec")) {
      minutes = value / 60;
    } else if (unit.startsWith("hour") || unit === "h" || unit.startsWith("hr")) {
      minutes = value * 60;
    } else if (unit.startsWith("day") || unit === "d") {
      minutes = value * 1440;
    } else {
      minutes = value;
    }
    targets.push({ raw: match[0], minutes });
  }
  return targets;
}

export function checkRpoConsistency(documents) {
  const violations = [];
  let checked = 0;
  for (const [name, text] of Object.entries(documents)) {
    for (const target of extractRpoTargets(text)) {
      checked += 1;
      if (Math.abs(target.minutes - 15) > 0.001) {
        violations.push(`${name} states a contradictory RPO target (${target.minutes} minutes): ${target.raw}`);
      }
    }
  }
  if (checked === 0) {
    violations.push("no explicit RPO target was found in the Phase 3 documents");
  }
  return violations;
}

export function checkRollbackDrillConsistency({
  operationsText,
  releaseText,
  phase10Text,
  evidence,
}) {
  const violations = [];
  const executedAt = String(evidence?.executedAt ?? "");
  const date = executedAt.slice(0, 10);
  if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) {
    violations.push("canary drill evidence is missing executedAt");
    return violations;
  }
  if (!/rollback:\s*\{|"rollback":\s*\{/.test(JSON.stringify(evidence))) {
    violations.push("canary drill evidence is missing the rollback section");
  }
  if (!releaseText.includes(date)) {
    violations.push(`release runbook does not record the executed rollback drill date ${date}`);
  }
  if (/no live canary or rollback drill has been executed/i.test(operationsText)) {
    violations.push("operations runbook still claims the rollback drill was not executed");
  }
  if (!operationsText.includes(date) || !/rollback drill/i.test(operationsText)) {
    violations.push(`operations runbook does not record the ${date} rollback drill status`);
  }
  if (/^-\s*The canary was not executed:/m.test(phase10Text)) {
    violations.push("phase 10 readiness still claims the canary was not executed without qualifying production");
  }
  if (!/production canary was not executed/i.test(phase10Text)) {
    violations.push("phase 10 readiness must distinguish the deferred production canary");
  }
  if (/liveProduction:\s*false|"liveProduction":\s*false/i.test(JSON.stringify(evidence))) {
    if (!/local HTTP canary harness|local-http-canary-harness/i.test(releaseText)) {
      violations.push("release runbook must state the drill ran in the local harness, not production");
    }
  }
  const detected = evidence?.rollback?.detectedAfterMs;
  const restored = evidence?.rollback?.restoredAfterMs;
  if (Number.isFinite(detected)) {
    const match = releaseText.match(/Detection took (\d+) ms/);
    if (!match || Number(match[1]) !== detected) {
      violations.push(`release runbook detection time does not match evidence (${detected} ms)`);
    }
  }
  if (Number.isFinite(restored)) {
    const match = releaseText.match(/restore completed at (\d+) ms/);
    if (!match || Number(match[1]) !== restored) {
      violations.push(`release runbook restore time does not match evidence (${restored} ms)`);
    }
  }
  return violations;
}

/** Audits Phase 3 claims against the implementing configuration files. */
export function checkImplementationClaims({ documents, configs }) {
  const violations = [];
  const all = Object.values(documents).join("\n");
  const claims = [
    {
      name: "backup encryption",
      pattern: /backup encryption|encrypted `pg_dump`|GPG AES-256/i,
      backing: () =>
        /gpg --batch --yes/.test(configs.pgBackup ?? "") &&
        /--symmetric --cipher-algo AES256/.test(configs.pgBackup ?? "") &&
        /BACKUP_ENCRYPTION_KEY/.test(configs.pgBackup ?? ""),
      evidence: "infra/k8s/base/pg-backup-cronjob.yaml GPG AES256 encryption",
    },
    {
      name: "WAL archiving",
      pattern: /WAL archiving/i,
      backing: () =>
        /archive_mode=on/.test(configs.postgres ?? "") &&
        /wal-shipper/.test(configs.postgres ?? ""),
      evidence: "infra/k8s/platform/dev/postgres.yaml archive_mode and wal-shipper",
    },
    {
      name: "bucket versioning",
      pattern: /bucket versioning|object versioning|Versioned with object lock/i,
      backing: () => /mc version enable/.test(configs.pgBackup ?? ""),
      evidence: "pg-backup-cronjob bucket versioning commands",
    },
    {
      name: "replication monitoring",
      pattern: /replication monitoring|awap_replication_|replicationCadence/i,
      backing: () =>
        /mirror/i.test(configs.minioReplication ?? "") &&
        /PUSHGATEWAY_URL/.test(configs.minioReplication ?? "") &&
        /awap_replication_/.test(configs.alertRules ?? ""),
      evidence: "minio-replication-cronjob metrics reporter and alert rules",
    },
    {
      name: "DR overlay",
      pattern: /DR overlay/i,
      backing: () => /kind:\s*Kustomization/.test(configs.drOverlay ?? ""),
      evidence: "infra/k8s/overlays/dr/kustomization.yaml",
    },
  ];
  for (const claim of claims) {
    if (claim.pattern.test(all) && !claim.backing()) {
      violations.push(`docs claim ${claim.name} without the implementing configuration (${claim.evidence})`);
    }
  }
  return violations;
}

export function checkComplianceInventory({ inventoryText, resolvePath }) {
  const violations = [];
  if (!inventoryText.includes("## Phase 3 enterprise controls")) {
    violations.push("compliance inventory is missing the Phase 3 enterprise controls section");
    return violations;
  }
  const section = inventoryText.slice(inventoryText.indexOf("## Phase 3 enterprise controls"));
  const rows = section
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter((line) => line.startsWith("|") && !/^\|\s*-+/.test(line))
    .slice(1);
  if (rows.length === 0) {
    violations.push("Phase 3 table has no control rows");
  }
  for (const row of rows) {
    const cells = row
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((cell) => cell.trim());
    if (cells.length < 6) {
      violations.push(`Phase 3 row has ${cells.length} columns; expected 6: ${row.slice(0, 60)}`);
      continue;
    }
    const [control, , , , evidence, gap] = cells;
    const links = [...row.matchAll(/\[[^\]]+\]\(([^)]+)\)/g)].map((match) => match[1]);
    for (const link of links) {
      if (/^https?:\/\//.test(link) || link.startsWith("#")) {
        continue;
      }
      if (!resolvePath(link)) {
        violations.push(`${control}: evidence link does not resolve: ${link}`);
      }
    }
    if (evidence && !/\[[^\]]+\]\([^)]+\)/.test(evidence)) {
      violations.push(`${control}: Phase 3 evidence must link a real repository file`);
    }
    if (gap && !/^none$/i.test(gap)) {
      const hasIssue = /#\d+/.test(gap) || /github\.com\/[^)]+\/issues\/\d+/.test(gap);
      if (!hasIssue) {
        violations.push(`${control}: open gap must link an issue before it can stay open: ${gap}`);
      }
    }
  }
  for (const match of inventoryText.matchAll(/\[[^\]]+\]\(([^)]+)\)/g)) {
    const link = match[1];
    if (/^https?:\/\//.test(link) || link.startsWith("#")) {
      continue;
    }
    if (!resolvePath(link)) {
      violations.push(`compliance inventory evidence link is dead: ${link}`);
    }
  }
  return violations;
}

export function checkSsoMessages({ en, tr, uiSource, backendSource }) {
  const violations = [];
  for (const [locale, messages] of [["en", en], ["tr", tr]]) {
    if (!messages?.["auth.ssoEmpty"]) {
      violations.push(`${locale} locale is missing auth.ssoEmpty`);
    }
  }
  if (violations.length > 0) {
    return violations;
  }
  const enMessage = en["auth.ssoEmpty"];
  const trMessage = tr["auth.ssoEmpty"];
  if (/Single sign-on is not available|SSO is not enabled/i.test(enMessage)) {
    violations.push("en auth.ssoEmpty still claims SSO is not available");
  }
  if (/tek oturum açma kullanılamıyor|SSO etkin değil/i.test(trMessage)) {
    violations.push("tr auth.ssoEmpty still claims SSO is not available");
  }
  const enCapability = /provider/i.test(enMessage);
  const trCapability = /sağlayıcı/i.test(trMessage);
  if (enCapability !== trCapability) {
    violations.push("en and tr SSO messages disagree on the enabled capability");
  }
  if (!enCapability || !trCapability) {
    violations.push("SSO messages must describe provider configuration/administration");
  }
  if (!/auth\.ssoEmpty/.test(uiSource ?? "")) {
    violations.push("SSO provider section no longer renders auth.ssoEmpty");
  }
  if (!/class SsoProviderSection|SsoProviderSection/.test(backendSource ?? "")) {
    violations.push("SSO capability source cannot be confirmed");
  }
  return violations;
}
