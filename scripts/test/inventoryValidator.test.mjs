// Compliance test matrix: inventory and compliance-claim validators (issue 658).
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { parseTable } from "../lib/audit-records.mjs";
import { validateInventory } from "../lib/kvkk-audit.mjs";

const ROOT = join(dirname(fileURLToPath(import.meta.url)), "../..");
const NOW = "2026-12-29";
const J = "backend/identity/src/main/java/com/awap";
const CONFIG = {
  awap: {
    notification: {
      "read-retention-days": 30,
      providers: { email: { enabled: false } },
    },
  },
};
const HEADER = `| Data category | Examples | Purpose | Legal basis (GDPR / KVKK) | Storage | Retention | Erasure / anonymisation | Evidence |
|---|---|---|---|---|---|---|---|`;

function inventory(rows) {
  return `# Data processing inventory and retention policy (KVKK / GDPR)\n\n## Processing inventory\n\n${HEADER}\n${rows.join("\n")}\n\n## Cross-border transfer\n\nText.\n`;
}

/** Extracts the documented storage tables from the processing inventory Storage column. */
function storageTables(markdown) {
  const start = markdown.indexOf("## Processing inventory");
  const section = markdown.slice(start, markdown.indexOf("\n## ", start + 1));
  const table = parseTable(section);
  const storageIndex = table.header.findIndex((cell) => /^storage$/i.test(cell));
  const tables = new Set();
  for (const row of table.rows) {
    for (const match of String(row[storageIndex] ?? "").matchAll(/`([a-z][a-z0-9_]*)`/g)) {
      if (!/^awap-/.test(match[1])) {
        tables.add(match[1]);
      }
    }
  }
  return [...tables].sort();
}

function missingErasureTables(inventoryMarkdown, source) {
  return storageTables(inventoryMarkdown).filter((table) => !source.includes(table));
}

test("InventoryValidatorTest accepts every inventory claim with a resolvable path", () => {
  const rows = [
    `| Identity data | e-mail | auth | Art. 6(1)(b) / KVKK 5(2)(c) | users | Account lifetime | hard delete | \`${J}/identity/domain/User.java\`, \`${J}/identity/domain/SsoIdentity.java\` |`,
    `| Notifications | address | messaging | Art. 6(1)(b) | notification_deliveries | 30 d read | purge | \`awap.notification.read-retention-days\` |`,
  ];
  const result = validateInventory(inventory(rows), {
    exists: (path) => path.endsWith("User.java") || path.endsWith("SsoIdentity.java"),
    config: CONFIG,
  });
  assert.deepEqual(result.violations, []);
  const kvkk = spawnSync(process.execPath, ["scripts/check-kvkk-audit.mjs", "--now", NOW], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(kvkk.status, 0, kvkk.stderr);
  assert.match(kvkk.stdout, /8 inventory categor\(ies\) verified/);
  const compliance = spawnSync("sh", ["scripts/check-compliance.sh"], {
    cwd: ROOT,
    encoding: "utf8",
  });
  assert.equal(compliance.status, 0, compliance.stderr);
  assert.match(compliance.stdout, /all compliance inventory references resolve/);
});

test("InventoryValidatorTest fails for a claim without an implementation path and for a missing legal basis", () => {
  const rows = [
    `| Identity data | e-mail | auth |  | users | Account lifetime | hard delete | \`${J}/identity/domain/User.java\` |`,
    `| Audit trail | actor | audit | Art. 6(1)(c) | organization_audit_events | 400 d | minimise |  |`,
    `| Dead path | e-mail | auth | Art. 6(1)(b) | users | Account lifetime | hard delete | \`${J}/identity/domain/Missing.java\` |`,
  ];
  const result = validateInventory(inventory(rows), {
    exists: (path) => path.endsWith("User.java"),
    config: CONFIG,
  });
  const joined = result.violations.join("\n");
  assert.match(joined, /category "Identity data" has no legal basis/);
  assert.match(joined, /category "Audit trail" has no evidence token/);
  assert.match(joined, /evidence path does not exist: .*Missing\.java/);

  const root = mkdtempSync(join(tmpdir(), "inventory-claim-"));
  try {
    mkdirSync(join(root, "docs"), { recursive: true });
    mkdirSync(join(root, "scripts"), { recursive: true });
    writeFileSync(join(root, "scripts/backup.sh"), "#!/bin/sh\n");
    writeFileSync(
      join(root, "docs/compliance-inventory.md"),
      `# Inventory\n\n## Control → implementation map\n\n| Control | SOC 2 | ISO 27001 | GDPR / KVKK | Implementation |\n|---|---|---|---|---|\n| Backup | CC7.5 | A.12.3 | Art. 32 | Nightly backup runs somewhere. |\n`,
    );
    const missingLink = spawnSync("sh", ["scripts/check-compliance.sh"], {
      cwd: ROOT,
      encoding: "utf8",
      env: { ...process.env, COMPLIANCE_ROOT: root },
    });
    assert.equal(missingLink.status, 1);
    assert.match(missingLink.stderr, /claim lacks an implementation reference/);

    writeFileSync(
      join(root, "docs/compliance-inventory.md"),
      `# Inventory\n\n## Control → implementation map\n\n| Control | SOC 2 | ISO 27001 | GDPR / KVKK | Implementation |\n|---|---|---|---|---|\n| Backup | CC7.5 | A.12.3 | Art. 32 | [\`backup\`](../scripts/backup.sh). |\n`,
    );
    const deadLink = spawnSync("sh", ["scripts/check-compliance.sh"], {
      cwd: ROOT,
      encoding: "utf8",
      env: { ...process.env, COMPLIANCE_ROOT: root },
    });
    assert.equal(deadLink.status, 0, deadLink.stderr);
    rmSync(join(root, "scripts/backup.sh"));
    const missingFile = spawnSync("sh", ["scripts/check-compliance.sh"], {
      cwd: ROOT,
      encoding: "utf8",
      env: { ...process.env, COMPLIANCE_ROOT: root },
    });
    assert.equal(missingFile.status, 1);
    assert.match(missingFile.stderr, /referenced file missing/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("every processing inventory storage table has an erasure compliance fixture entry", () => {
  const inventoryText = readFileSync(join(ROOT, "docs/data-processing-inventory.md"), "utf8");
  const fixtureSource = [
    readFileSync(join(ROOT, "backend/identity/src/test/java/com/awap/compliance/ComplianceTestSupport.java"), "utf8"),
    readFileSync(join(ROOT, "backend/identity/src/test/java/com/awap/compliance/ErasureComplianceIT.java"), "utf8"),
  ].join("\n");
  const tables = storageTables(inventoryText);
  assert.equal(tables.length, 12, `expected the 12 documented tables, got ${tables.join(", ")}`);
  assert.deepEqual(missingErasureTables(inventoryText, fixtureSource), []);

  const extraRow = inventory([
    `| Shadow profile | interests | analytics | Art. 6(1)(f) | \`shadow_profiles\` | 30 d | delete | \`${J}/identity/domain/User.java\` |`,
  ].concat([]));
  const withDocumented = inventoryText.replace(
    "\n\nThe Evidence column",
    "\n| Shadow profile | interests | analytics | Art. 6(1)(f) | `shadow_profiles` | 30 d | delete | `"
      + J
      + "/identity/domain/User.java` |\n\nThe Evidence column",
  );
  assert.deepEqual(missingErasureTables(withDocumented, fixtureSource), ["shadow_profiles"]);
  assert.ok(missingErasureTables(extraRow, fixtureSource).includes("shadow_profiles"));
});
