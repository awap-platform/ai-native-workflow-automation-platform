// Issue #419: the .gitleaks.toml ruleset must actually detect the patterns it claims to cover.
// The test runs the pinned gitleaks CLI against throwaway directories so a regression in the
// rules (or a config that only contains an allowlist) fails CI.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
const configPath = join(repoRoot, ".gitleaks.toml");
const probe = spawnSync("gitleaks", ["version"], { encoding: "utf8" });
const available = probe.status === 0;

function scan(files) {
  const directory = mkdtempSync(join(tmpdir(), "awap-gitleaks-"));
  try {
    for (const [name, content] of Object.entries(files)) {
      writeFileSync(join(directory, name), content);
    }
    return spawnSync(
      "gitleaks",
      [
        "detect",
        "--no-git",
        "--source",
        directory,
        "--config",
        configPath,
        "--redact",
        "--no-banner",
      ],
      { encoding: "utf8" },
    );
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

test("detects a bare YAML secret assignment", { skip: !available }, () => {
  const result = scan({ "application.yml": "jwt:\n  secret: SuperSecretValue1234567890\n" });

  assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`);
});

test("detects an env-style token assignment", { skip: !available }, () => {
  const result = scan({ ".env": "AI_INTERNAL_TOKEN=local-dev-internal-token\n" });

  assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`);
});

test("detects a PEM private key", { skip: !available }, () => {
  const result = scan({
    "key.pem": "-----BEGIN RSA PRIVATE KEY-----\nMIIE\n-----END RSA PRIVATE KEY-----\n",
  });

  assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`);
});

test("a clean tree passes", { skip: !available }, () => {
  const result = scan({ "README.md": "nothing to see here\n" });

  assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`);
});

test("reviewed example files are allowlisted", { skip: !available }, () => {
  const result = scan({ "config.example": "jwt:\n  secret: SuperSecretValue1234567890\n" });

  assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`);
});
