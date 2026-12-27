// KVKK/GDPR audit tests (issue 650).
//
// Covers the inventory row rules (legal basis, retention, evidence tokens), the audit record schema
// (sections, gaps, sub-processor coverage, personal data guard, review cycle) and the CLI exit
// contract of scripts/check-kvkk-audit.mjs.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { parseSections, splitFrontMatter } from "../lib/audit-records.mjs";
import {
  configuredProviders,
  configKeyExists,
  validateAuditRecord,
  validateInventory,
} from "../lib/kvkk-audit.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const SCRIPT = join(ROOT, "scripts/check-kvkk-audit.mjs");
const NOW = "2026-12-27";
const J = "backend/identity/src/main/java/com/awap";

const CONFIG = {
  awap: {
    notification: {
      "read-retention-days": 30,
      providers: {
        email: { enabled: false },
        slack: { enabled: false },
      },
    },
    ai: { openai: { "base-url": "https://example.invalid/v1" } },
    knowledge: { embedding: { model: "text-embedding-v1" } },
  },
};

const INVENTORY_HEADER = `| Data category | Examples | Purpose | Legal basis (GDPR / KVKK) | Storage | Retention | Erasure / anonymisation | Evidence |
|---|---|---|---|---|---|---|---|`;

function inventory(rows, header = INVENTORY_HEADER) {
  return `# Data processing inventory and retention policy (KVKK / GDPR)\n\n## Processing inventory\n\n${header}\n${rows.join("\n")}\n\n## Cross-border transfer\n\nText.\n`;
}

const ROWS = [
  `| Identity data | e-mail | auth | Art. 6(1)(b) / KVKK 5(2)(c) | users | Account lifetime | soft delete | \`${J}/identity/domain/User.java\` |`,
  `| Notifications | address | messaging | Art. 6(1)(b) | deliveries | 30 d read | purge | \`awap.notification.read-retention-days\` |`,
  `| Execution logs | outcomes | debug | Art. 6(1)(f) | logs | 7 d | purge | \`${J}/engine/domain/ExecutionLog.java\`, #653 |`,
];

const REACHABLE = (path) => path.endsWith("User.java") || path.endsWith("ExecutionLog.java");

const SUB_PROCESSORS = [
  { id: "email", provider: "SMTP relay", purpose: "e-mail", transfer: "SMTP over STARTTLS" },
  { id: "slack", provider: "Slack webhook", purpose: "chat", transfer: "HTTPS webhook" },
  { id: "openai", provider: "OpenAI-compatible endpoint", purpose: "copilot", transfer: "HTTPS" },
  { id: "embedding", provider: "Embedding endpoint", purpose: "knowledge", transfer: "HTTPS" },
];

const GAPS = [{ id: "G1", statement: "Erasure is not implemented.", issue: "#651" }];

function auditMeta(overrides = {}) {
  return {
    type: "kvkk-gdpr-compliance-audit",
    id: "KVKK-GDPR-2026",
    reviewed_at: "2026-12-20",
    owner: "dpo",
    review_cycle_days: 365,
    status: "open-gaps",
    sub_processors: SUB_PROCESSORS,
    gaps: GAPS,
    ...overrides,
  };
}

function auditSections(overrides = {}) {
  return {
    Scope: "The processing inventory and the retention schedulers.",
    "Inventory verification":
      "- Identity data: verified.\n- Notifications: verified.\n- Execution logs: verified.",
    "Legal basis": "Art. 6(1)(b) for each category.",
    "Retention verification": "Schedulers and configuration keys verified.",
    "Access logs and masking": "PiiMasker masks e-mail addresses and tokens.",
    "Deletion and anonymisation": "Soft delete today; erasure is gap G1.",
    "Sub-processors": "Every configured provider is listed.",
    Transfers: "Data stays in the configured region.",
    "Open gaps": "| Gap | Statement | Issue |\n|---|---|---|\n| G1 | Erasure | #651 |",
    "Data subject request workflow":
      "| Stage | Owner | Timeline |\n|---|---|---|\n| Intake | dpo | day 0 |",
    Review: "Reviewed 2026-12-20.",
    ...overrides,
  };
}

function record(meta, sections) {
  const frontMatter = ["---"];
  for (const [key, value] of Object.entries(meta)) {
    if (Array.isArray(value) && value.length === 0) {
      frontMatter.push(`${key}: []`);
    } else if (Array.isArray(value)) {
      frontMatter.push(`${key}:`);
      for (const entry of value) {
        const entries = Object.entries(entry);
        entries.forEach(([field, fieldValue], index) => {
          const prefix = index === 0 ? "  - " : "    ";
          frontMatter.push(`${prefix}${field}: ${JSON.stringify(fieldValue)}`);
        });
      }
    } else {
      frontMatter.push(`${key}: ${JSON.stringify(value)}`);
    }
  }
  frontMatter.push("---", "");
  const body = Object.entries(sections)
    .filter(([, content]) => content !== null && content !== undefined)
    .map(([heading, content]) => `## ${heading}\n\n${content}\n`)
    .join("\n");
  return `${frontMatter.join("\n")}\n# KVKK/GDPR compliance audit\n\n${body}`;
}

function validateAudit(meta, sections, context = {}) {
  const text = record(meta, sections);
  const { meta: parsedMeta, body, error } = splitFrontMatter(text);
  assert.equal(error, undefined, "fixture must carry valid front matter");
  return validateAuditRecord(parsedMeta, parseSections(body), text, {
    config: CONFIG,
    now: NOW,
    ...context,
  });
}

test("kvkkInventory accepts an inventory where every row has legal basis, retention and an existing evidence path", () => {
  const result = validateInventory(inventory(ROWS), {
    exists: REACHABLE,
    config: CONFIG,
  });
  assert.deepEqual(result.violations, []);
  assert.equal(result.rows.length, 3);
});

test("kvkkInventory accepts the audit record with all required sections", () => {
  const violations = validateAudit(auditMeta(), auditSections());
  assert.deepEqual(violations, []);
});

test("kvkkInventory confirms every configured external provider appears in the sub-processor list", () => {
  assert.deepEqual(configuredProviders(CONFIG), ["email", "embedding", "openai", "slack"]);

  const missing = validateAudit(
    auditMeta({ sub_processors: SUB_PROCESSORS.filter((entry) => entry.id !== "openai") }),
    auditSections(),
  );
  assert.match(
    missing.join("\n"),
    /configured provider "openai" is missing from the sub-processor list/,
  );
});

test("kvkkInventory passes on the committed inventory and audit record", () => {
  const result = spawnSync(process.execPath, [SCRIPT, "--now", NOW], { cwd: ROOT, encoding: "utf8" });
  assert.equal(result.status, 0, result.stderr);
  assert.match(result.stdout, /8 inventory categor\(ies\) verified and the audit record is current/);
});

test("kvkkInventory fails when a row lacks a legal basis or retention period", () => {
  const rows = [
    `| Identity data | e-mail | auth |  | users | Account lifetime | soft delete | \`${J}/identity/domain/User.java\` |`,
    `| Notifications | address | messaging | Art. 6(1)(b) | deliveries | - | purge | \`${J}/identity/domain/User.java\` |`,
    `| Empty | | | Art. 6(1)(b) | rows | 30 d | purge |  |`,
  ];
  const result = validateInventory(inventory(rows), { exists: REACHABLE, config: CONFIG });
  const joined = result.violations.join("\n");
  assert.match(joined, /category "Identity data" has no legal basis/);
  assert.match(joined, /category "Notifications" has no retention entry/);
  assert.match(joined, /category "Empty" has no evidence token/);
});

test("kvkkInventory fails when an evidence path does not exist", () => {
  const rows = [
    `| Identity data | e-mail | auth | Art. 6(1)(b) | users | Account lifetime | soft delete | \`${J}/identity/domain/Missing.java\` |`,
  ];
  const result = validateInventory(inventory(rows), { exists: REACHABLE, config: CONFIG });
  assert.match(result.violations.join("\n"), /evidence path does not exist: .*Missing\.java/);
});

test("kvkkInventory validates configuration keys, path safety and issue references in an evidence cell", () => {
  const rows = [
    `| Identity data | e-mail | auth | Art. 6(1)(b) | users | Account lifetime | soft delete | \`awap.notification.missing-key\` |`,
    `| Notifications | address | messaging | Art. 6(1)(b) | deliveries | 30 d | purge | \`/etc/passwd\` |`,
    `| Execution logs | outcomes | debug | Art. 6(1)(f) | logs | 7 d | purge | \`../outside.md\` |`,
    `| Audit trail | actor | audit | Art. 6(1)(c) | audit | 400 d | minimise | plain-token |`,
    `| Backups | dump | dr | Art. 32 | minio | 90 d | expire | \`singleword\` |`,
    `| Workflow data | forms | contract | Art. 6(1)(b) | forms | 30 d | purge | #654 |`,
  ];
  const result = validateInventory(inventory(rows), {
    exists: REACHABLE,
    config: CONFIG,
    issues: new Map([[654, "closed"]]),
  });
  const joined = result.violations.join("\n");
  assert.match(joined, /configuration key is not present in application\.yml: awap\.notification\.missing-key/);
  assert.match(joined, /evidence "\/etc\/passwd" must be a repository-relative path/);
  assert.match(joined, /evidence "\.\.\/outside\.md" must stay inside the repository/);
  assert.match(joined, /evidence "plain-token" must be a backticked repository path/);
  assert.match(joined, /evidence "singleword" must be a repository path or a dotted configuration key/);
  assert.match(joined, /category "Workflow data" cites closed issue #654/);
});

test("kvkkInventory fails when an inventory table is missing a required column", () => {
  const header = [
    "| Data category | Examples | Purpose | Legal basis (GDPR / KVKK) | Storage | Retention | Erasure / anonymisation |",
    "|---|---|---|---|---|---|---|",
  ].join("\n");
  const result = spawnSync(
    process.execPath,
    [
      SCRIPT,
      "--root",
      fixtureRoot({
        "docs/data-processing-inventory.md": inventory([ROWS[0]], header),
        "docs/compliance/kvkk-gdpr-audit.md": record(auditMeta(), auditSections()),
        "backend/identity/src/main/resources/application.yml": "awap:\n  environment: local\n",
      }),
      "--now",
      NOW,
    ],
    { cwd: ROOT, encoding: "utf8" },
  );
  assert.equal(result.status, 2);
  assert.match(result.stderr, /is missing the column\(s\): Evidence/);
});

function fixtureRoot(files) {
  const root = mkdtempSync(join(tmpdir(), "awap-kvkk-"));
  for (const [relative, content] of Object.entries(files)) {
    if (content === null) {
      continue;
    }
    const path = join(root, relative);
    mkdirSync(dirname(path), { recursive: true });
    writeFileSync(path, content, "utf8");
  }
  return root;
}

test("kvkkInventory fails when the audit record omits a required section or a category", () => {
  const missingSection = validateAudit(auditMeta(), auditSections({ Review: null }));
  assert.match(missingSection.join("\n"), /required section "## Review" is missing/);

  const emptySection = validateAudit(auditMeta(), auditSections({ Transfers: "" }));
  assert.match(emptySection.join("\n"), /required section "## Transfers" is empty/);

});

test("kvkkInventory fails when the audit record does not cover an inventory category", () => {
  const root = fixtureRoot({
    "docs/data-processing-inventory.md": inventory(ROWS),
    "docs/compliance/kvkk-gdpr-audit.md": record(
      auditMeta(),
      auditSections({ "Inventory verification": "- Identity data: verified." }),
    ),
    "backend/identity/src/main/resources/application.yml":
      "awap:\n  notification:\n    read-retention-days: 30\n    providers:\n      email:\n        enabled: false\n      slack:\n        enabled: false\n  ai:\n    openai:\n      base-url: https://example.invalid/v1\n  knowledge:\n    embedding:\n      model: text-embedding-v1\n",
    "docs/User.java": "",
    "docs/ExecutionLog.java": "",
  });
  try {
    const result = spawnSync(process.execPath, [SCRIPT, "--root", root, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(result.status, 1);
    assert.match(
      result.stderr,
      /"Inventory verification" does not cover the inventory category "Notifications"/,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("kvkkInventory fails when a gap has no tracking issue or tracks a closed one", () => {
  const noIssue = validateAudit(
    auditMeta({ gaps: [{ id: "G1", statement: "Missing erasure flow.", issue: "-" }] }),
    auditSections(),
  );
  assert.match(noIssue.join("\n"), /gap G1 has no tracking issue/);

  const closed = validateAudit(auditMeta(), auditSections(), {
    issues: new Map([[651, "closed"]]),
  });
  assert.match(closed.join("\n"), /gap G1 tracks closed issue #651/);

  const badShape = validateAudit(
    auditMeta({ gaps: [{ id: "X1", statement: "", issue: "#651" }] }),
    auditSections(),
  );
  const joined = badShape.join("\n");
  assert.match(joined, /gap id "X1" must look like G1/);
  assert.match(joined, /gap X1 has no statement/);

  const nocGaps = validateAudit(auditMeta({ gaps: null }), auditSections());
  assert.match(nocGaps.join("\n"), /"gaps" must be a list/);
});

test("kvkkInventory flags an e-mail address or token in the audit record", () => {
  const fakeToken = ["ghp_", "abcdefghijklmnopqrstuvwxyz", "0123456789"].join("");
  const email = validateAudit(
    auditMeta(),
    auditSections({ Review: "Contact the auditor at auditor.contact@example.com." }),
  );
  assert.match(email.join("\n"), /the record contains an e-mail address/);

  const token = validateAudit(auditMeta(), auditSections({ Review: `Sampled ${fakeToken}.` }));
  assert.match(token.join("\n"), /the record contains an access token/);
});

test("kvkkInventory fails when the review date is older than the documented cycle", () => {
  const result = validateAudit(auditMeta(), auditSections(), { now: "2027-12-21" });
  assert.match(result.join("\n"), /the review is 366 days old; the documented review cycle is 365 days/);
});

test("kvkkInventory validates the audit front matter fields and status consistency", () => {
  const wrongType = validateAudit(auditMeta({ type: "other" }), auditSections());
  assert.match(wrongType.join("\n"), /type must be kvkk-gdpr-compliance-audit/);

  const blankFields = validateAudit(
    auditMeta({ id: "", owner: "", reviewed_at: "27-12-2026", review_cycle_days: 0, status: "current" }),
    auditSections(),
  );
  const joined = blankFields.join("\n");
  assert.match(joined, /"id" is required/);
  assert.match(joined, /"owner" must name the accountable role/);
  assert.match(joined, /"reviewed_at" must be an ISO date/);
  assert.match(joined, /"review_cycle_days" must be a positive integer/);
  assert.match(joined, /status is current but 1 gap\(s\) are open/);

  const noGapWithOpenStatus = validateAudit(auditMeta({ gaps: [] }), auditSections());
  assert.match(noGapWithOpenStatus.join("\n"), /status is open-gaps but no gap is listed/);

  const future = validateAudit(auditMeta(), auditSections(), { now: "2026-12-01" });
  assert.match(future.join("\n"), /reviewed_at 2026-12-20 is in the future/);
});

test("kvkkInventory validates the sub-processor entries", () => {
  const violations = validateAudit(
    auditMeta({
      sub_processors: [
        { id: "email", provider: "SMTP relay", purpose: "e-mail", transfer: "SMTP" },
        { id: "email", provider: "SMTP relay", purpose: "e-mail", transfer: "SMTP" },
        { id: "slack", provider: "", purpose: "chat", transfer: "" },
        { id: "Bad Id", provider: "x", purpose: "y", transfer: "z" },
      ],
    }),
    auditSections(),
  );
  const joined = violations.join("\n");
  assert.match(joined, /duplicate sub-processor id email/);
  assert.match(joined, /sub-processor slack has no provider/);
  assert.match(joined, /sub-processor slack has no transfer/);
  assert.match(joined, /sub-processor id "Bad Id" must be a lowercase slug/);
  assert.match(joined, /configured provider "embedding" is missing from the sub-processor list/);
  assert.match(joined, /configured provider "openai" is missing from the sub-processor list/);

  const none = validateAudit(auditMeta({ sub_processors: [] }), auditSections());
  assert.match(none.join("\n"), /"sub_processors" must list every configured external provider/);
});

test("kvkkInventory config helpers read the dotted key and ignore unknown branches", () => {
  assert.equal(configKeyExists(CONFIG, "awap.notification.providers.email.enabled"), true);
  assert.equal(configKeyExists(CONFIG, "awap.notification.missing-key"), false);
  assert.equal(configKeyExists(CONFIG, "spring.datasource.url"), false);
  assert.deepEqual(configuredProviders({}), []);
});

test("kvkkInventory CLI exits 2 for missing or malformed inputs and 1 on a record violation", () => {
  const validInventory = inventory(ROWS);
  const validConfig = "awap:\n  notification:\n    providers:\n      email:\n        enabled: false\n";
  const missingConfig = fixtureRoot({
    "docs/data-processing-inventory.md": validInventory,
    "docs/compliance/kvkk-gdpr-audit.md": record(auditMeta(), auditSections()),
  });
  try {
    const result = spawnSync(process.execPath, [SCRIPT, "--root", missingConfig, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(result.status, 2);
    assert.match(result.stderr, /cannot read .*application\.yml/);
  } finally {
    rmSync(missingConfig, { recursive: true, force: true });
  }

  const complete = fixtureRoot({
    "docs/data-processing-inventory.md": validInventory,
    "docs/compliance/kvkk-gdpr-audit.md": record(auditMeta(), auditSections()),
    "backend/identity/src/main/resources/application.yml": validConfig,
  });
  try {
    // The fixture config has one provider and the record lists email plus the other three, so the
    // evidence paths are the only thing left to decide: they do not exist under this root.
    const missingEvidence = spawnSync(process.execPath, [SCRIPT, "--root", complete, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(missingEvidence.status, 1);
    assert.match(missingEvidence.stderr, /evidence path does not exist/);

    writeFileSync(join(complete, "docs/empty.md"), "", "utf8");
    const emptyInventory = spawnSync(
      process.execPath,
      [SCRIPT, "--root", complete, "--inventory", "docs/empty.md", "--now", NOW],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(emptyInventory.status, 2);
    assert.match(emptyInventory.stderr, /docs\/empty\.md is empty/);

    const missingAudit = spawnSync(
      process.execPath,
      [SCRIPT, "--root", complete, "--audit", "docs/absent.md", "--now", NOW],
      { cwd: ROOT, encoding: "utf8" },
    );
    assert.equal(missingAudit.status, 2);
    assert.match(missingAudit.stderr, /cannot read docs\/absent\.md/);

    writeFileSync(join(complete, "backend/identity/src/main/resources/application.yml"), "awap: [\n", "utf8");
    const badYaml = spawnSync(process.execPath, [SCRIPT, "--root", complete, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(badYaml.status, 2);
    assert.match(badYaml.stderr, /is not valid YAML/);

    const badNow = spawnSync(process.execPath, [SCRIPT, "--now", "27-12-2026"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(badNow.status, 2);
    assert.match(badNow.stderr, /--now must be an ISO date/);

    const bogus = spawnSync(process.execPath, [SCRIPT, "--bogus"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(bogus.status, 2);
    assert.match(bogus.stderr, /unknown option --bogus/);

    const missingValue = spawnSync(process.execPath, [SCRIPT, "--root"], { cwd: ROOT, encoding: "utf8" });
    assert.equal(missingValue.status, 2);
    assert.match(missingValue.stderr, /missing value for --root/);
  } finally {
    rmSync(complete, { recursive: true, force: true });
  }
});

test("kvkkInventory records without front matter fail with a clear message", () => {
  const result = spawnSync(process.execPath, [SCRIPT, "--now", NOW], {
    cwd: ROOT,
    encoding: "utf8",
    env: process.env,
  });
  assert.equal(result.status, 0, result.stderr);

  const root = fixtureRoot({
    "docs/data-processing-inventory.md": inventory(ROWS),
    "docs/compliance/kvkk-gdpr-audit.md": "# No front matter\n\n## Scope\n\nText.\n",
    "backend/identity/src/main/resources/application.yml": "awap:\n  environment: local\n",
    "docs/User.java": "",
    "docs/ExecutionLog.java": "",
  });
  try {
    const withoutFrontMatter = spawnSync(process.execPath, [SCRIPT, "--root", root, "--now", NOW], {
      cwd: ROOT,
      encoding: "utf8",
    });
    assert.equal(withoutFrontMatter.status, 1);
    assert.match(withoutFrontMatter.stderr, /kvkk-gdpr-audit\.md: the record has no YAML front matter block/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
