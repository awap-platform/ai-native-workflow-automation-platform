// Issue #606: the pre-commit fallback scanner must block plain-text secrets before commit even
// when gitleaks is not installed, and it must look only at staged added lines.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import {
  formatFinding,
  isAllowlisted,
  matchLine,
  scanPatch,
  scanStaged,
  scanText,
  shannonEntropy,
} from "../scan-staged-secrets.mjs";

const repoRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..", "..");
const scannerPath = join(repoRoot, "scripts", "scan-staged-secrets.mjs");
const syntheticSecret = "localdevsecret1234";

function withRepository(callback) {
  const directory = mkdtempSync(join(tmpdir(), "awap-staged-secrets-"));
  try {
    const git = (...args) =>
      spawnSync("git", ["-C", directory, ...args], { encoding: "utf8" });
    assert.equal(git("init", "-q").status, 0);
    return callback({ directory, git });
  } finally {
    rmSync(directory, { recursive: true, force: true });
  }
}

function stage({ directory, git }, name, content) {
  const target = join(directory, name);
  mkdirSync(dirname(target), { recursive: true });
  writeFileSync(target, content);
  assert.equal(git("add", name).status, 0);
}

function runScanner(directory) {
  return spawnSync(process.execPath, [scannerPath, "--staged", "--cwd", directory], {
    encoding: "utf8",
  });
}

test("detects the high-confidence plain-text secret forms", () => {
  const cases = [
    ["application.yml", `jwt:\n  secret: ${syntheticSecret}\n`, "awap-yaml-secret-assignment"],
    [".env", `AI_INTERNAL_TOKEN=${syntheticSecret}\n`, "awap-env-secret-assignment"],
    [
      "application.properties",
      `api.key="${syntheticSecret}"\n`,
      "awap-quoted-secret-literal",
    ],
    ["key.pem", "-----BEGIN " + "PRIVATE KEY-----\n", "awap-pem-private-key"],
    ["infra/k8s/base/secret.yaml", "  stringData:\n    password: x\n", "awap-k8s-stringdata"],
  ];

  for (const [file, content, expectedRule] of cases) {
    const findings = scanText(file, content);
    assert.ok(
      findings.some((finding) => finding.ruleId === expectedRule),
      `${file} should be flagged by ${expectedRule}, got ${JSON.stringify(findings)}`,
    );
  }
});

test("a high-entropy value is detected and a low-entropy value is not", () => {
  const high = "aB3dE5fG7hI9jK1lM2nO4pQ6rS8tU0vW";
  assert.ok(shannonEntropy(high) >= 4.5);
  const finding = matchLine("application.yml", `  secret: ${high}`);
  assert.equal(finding?.ruleId, "awap-high-entropy-secret");

  assert.ok(shannonEntropy("aaaaaaaaaaaaaaaaaaaa") < 4.5);
  assert.equal(
    matchLine("application.yml", "  password: aaaaaaaaaaaaaaaaaaaaaaaa")?.ruleId,
    "awap-yaml-secret-assignment",
  );
});

test("a clean tree passes and allowlisted paths stay quiet", () => {
  assert.deepEqual(scanText("README.md", "nothing to see here\n"), []);
  assert.equal(isAllowlisted("scripts/test/scan-staged-secrets.test.mjs"), true);
  assert.equal(isAllowlisted("frontend/components/__tests__/fixture.ts"), true);
  assert.equal(isAllowlisted("infra/.env.example"), true);
  assert.deepEqual(
    scanText("scripts/test/fixtures/application.yml", `  secret: ${syntheticSecret}\n`),
    [],
  );
});

test("scanPatch only inspects added lines and handles deletions", () => {
  const patch = [
    "diff --git a/application.yml b/application.yml",
    "--- a/application.yml",
    "+++ b/application.yml",
    "@@ -1,2 +1,3 @@",
    " spring:",
    `+  secret: ${syntheticSecret}`,
    `-  password: ${syntheticSecret}`,
    " server:",
    "",
  ].join("\n");
  const findings = scanPatch("application.yml", patch);
  assert.equal(findings.length, 1);
  assert.equal(findings[0].line, 2);
  assert.equal(findings[0].ruleId, "awap-yaml-secret-assignment");
});

test("findings redact the secret from formatted output", () => {
  const finding = scanText("application.yml", `  secret: ${syntheticSecret}`)[0];
  const line = formatFinding(finding);
  assert.match(line, /\[REDACTED\]/);
  assert.doesNotMatch(line, new RegExp(syntheticSecret));
  assert.equal(finding.secret, syntheticSecret);
});

test("only staged added lines are scanned in a real repository", () => {
  withRepository((repository) => {
    const { directory, git } = repository;
    stage(repository, "README.md", "clean\n");
    assert.deepEqual(scanStaged(directory), []);

    // Unstaged secret: the commit would not contain it, so the hook must not flag it.
    writeFileSync(join(directory, "application.yml"), `jwt:\n  secret: ${syntheticSecret}\n`);
    assert.deepEqual(scanStaged(directory), []);

    // Stage it: now the hook must fail.
    assert.equal(git("add", "application.yml").status, 0);
    const findings = scanStaged(directory);
    assert.equal(findings.length, 1);
    assert.equal(findings[0].file, "application.yml");
    assert.equal(findings[0].line, 2);

    // Staged deletion of the secret is clean (removing a leak must not be blocked).
    writeFileSync(join(directory, "application.yml"), "jwt:\n  secret: ${JWT_SECRET}\n");
    assert.equal(git("add", "application.yml").status, 0);
    assert.deepEqual(scanStaged(directory), []);
  });
});

test("the CLI exits 1, redacts output and blocks a staged plain-text secret", () => {
  withRepository((repository) => {
    stage(repository, "application.yml", `jwt:\n  secret: ${syntheticSecret}\n`);
    const result = runScanner(repository.directory);
    assert.equal(result.status, 1, `${result.stdout}\n${result.stderr}`);
    assert.match(result.stderr, /plain-text secret detected/);
    assert.match(result.stderr, /application\.yml:2/);
    assert.doesNotMatch(result.stdout + result.stderr, new RegExp(syntheticSecret));
  });
});

test("the CLI exits 0 for clean staged changes and ignores allowlisted files", () => {
  withRepository((repository) => {
    stage(repository, "README.md", "clean\n");
    stage(
      repository,
      "scripts/test/fixtures/application.yml",
      `jwt:\n  secret: ${syntheticSecret}\n`,
    );
    const result = runScanner(repository.directory);
    assert.equal(result.status, 0, `${result.stdout}\n${result.stderr}`);
    assert.match(result.stdout, /OK no plain-text secrets in staged changes/);
  });
});

test("the pre-commit hook always runs the fallback scanner and fails closed", () => {
  const hook = readFileSync(join(repoRoot, ".husky", "pre-commit"), "utf8");
  assert.match(hook, /gitleaks protect --staged --no-banner --redact --config \.gitleaks\.toml/);
  assert.match(hook, /node scripts\/scan-staged-secrets\.mjs --staged/);
  assert.doesNotMatch(hook, /skipping the pre-commit secret scan/);
  const packageJson = JSON.parse(readFileSync(join(repoRoot, "package.json"), "utf8"));
  assert.equal(packageJson.scripts.prepare, "husky");
  assert.equal(packageJson.scripts["secrets:staged"], "node scripts/scan-staged-secrets.mjs --staged");
});
