import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";

const SCRIPT = "scripts/check-compliance.sh";

function fixture({ inventory, files = {} }) {
  const root = mkdtempSync(join(tmpdir(), "check-compliance-"));
  mkdirSync(join(root, "docs"), { recursive: true });
  for (const [relative, content] of Object.entries(files)) {
    const path = join(root, relative);
    mkdirSync(join(path, ".."), { recursive: true });
    writeFileSync(path, content);
  }
  const inventoryPath = join(root, "docs", "compliance-inventory.md");
  if (inventory !== null) {
    writeFileSync(inventoryPath, inventory);
  }
  return { root, inventoryPath };
}

function run(root, extra = {}) {
  return spawnSync("sh", [SCRIPT], {
    encoding: "utf8",
    env: { ...process.env, COMPLIANCE_ROOT: root, ...extra },
  });
}

const VALID_INVENTORY = `# Inventory

## Control → implementation map

| Control | SOC 2 | ISO 27001 | GDPR / KVKK | Implementation |
|---|---|---|---|---|
| Backup | CC7.5 | A.12.3 | Art. 32 | [\`backup.sh\`](../scripts/backup.sh): encrypted backup. |
| Secrets | CC6.1 | A.10.1 | Art. 32 | See [runbook](runbook.md). |
`;

test("check-compliance.test.mjs passes on an inventory whose links resolve", () => {
  const fx = fixture({
    inventory: VALID_INVENTORY,
    files: {
      "scripts/backup.sh": "#!/bin/sh\n",
      "docs/runbook.md": "# Runbook\n",
    },
  });
  try {
    const result = run(fx.root);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /check-compliance: OK all compliance inventory references resolve/);
  } finally {
    rmSync(fx.root, { recursive: true, force: true });
  }
});

test("check-compliance.test.mjs fails and names the missing file for a dead link", () => {
  const fx = fixture({
    inventory: VALID_INVENTORY.replace("../scripts/backup.sh", "../scripts/missing-backup.sh"),
    files: {
      "scripts/backup.sh": "#!/bin/sh\n",
      "docs/runbook.md": "# Runbook\n",
    },
  });
  try {
    const result = run(fx.root);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /FAIL referenced file missing: .*scripts\/missing-backup\.sh/);
    assert.match(result.stderr, /check-compliance: FAILED/);
  } finally {
    rmSync(fx.root, { recursive: true, force: true });
  }
});

test("check-compliance.test.mjs fails when an inventory claim lacks an implementation reference", () => {
  const inventory = `# Inventory

## Control → implementation map

| Control | SOC 2 | ISO 27001 | GDPR / KVKK | Implementation |
|---|---|---|---|---|
| Backup | CC7.5 | A.12.3 | Art. 32 | Nightly backup runs somewhere. |
`;
  const fx = fixture({ inventory });
  try {
    const result = run(fx.root);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /FAIL inventory claim lacks an implementation reference: \| Backup/);
  } finally {
    rmSync(fx.root, { recursive: true, force: true });
  }
});

test("check-compliance.test.mjs handles missing inventory fixtures and explicit inventory paths", () => {
  const fx = fixture({ inventory: null });
  try {
    const missing = run(fx.root);
    assert.equal(missing.status, 2);
    assert.match(missing.stderr, /ERROR inventory not readable/);

    const explicit = join(fx.root, "custom-inventory.md");
    writeFileSync(
      explicit,
      `## Control → implementation map\n| Control | Implementation |\n|---|---|\n| Backup | [script](scripts/backup.sh) |\n`,
    );
    mkdirSync(join(fx.root, "scripts"), { recursive: true });
    writeFileSync(join(fx.root, "scripts", "backup.sh"), "#!/bin/sh\n");
    const ok = run(fx.root, { COMPLIANCE_INVENTORY: explicit });
    assert.equal(ok.status, 0, ok.stderr);
    assert.equal(ok.stdout.includes("all compliance inventory references resolve"), true);
  } finally {
    rmSync(fx.root, { recursive: true, force: true });
  }
});
