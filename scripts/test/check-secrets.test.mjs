// Issue #742: the plain-text secret gate fails closed on committed secrets, ignores local build
// output through the tracked-file filter, and works in temp repositories without network access.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  symlinkSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { after, test } from "node:test";

const SCRIPT = join(import.meta.dirname, "..", "check-secrets.sh");
const SCRIPT_SOURCE = readFileSync(SCRIPT, "utf8");

function repository(files = {}) {
  const dir = mkdtempSync(join(tmpdir(), "check-secrets-"));
  mkdirSync(join(dir, "scripts"), { recursive: true });
  writeFileSync(join(dir, "scripts/check-secrets.sh"), SCRIPT_SOURCE);
  for (const [path, content] of Object.entries(files)) {
    mkdirSync(join(dir, path.split("/").slice(0, -1).join("/") || "."), { recursive: true });
    writeFileSync(join(dir, path), content);
  }
  spawnSync("git", ["init", "-q"], { cwd: dir });
  return dir;
}

function fakeGitleaks(dir, behavior) {
  const bin = join(dir, "fake-bin");
  mkdirSync(bin, { recursive: true });
  const path = join(bin, "gitleaks");
  writeFileSync(
    path,
    `#!/bin/sh
report=""
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--report-path" ]; then
    shift
    report="$1"
  fi
  shift
done
if [ -n "$report" ]; then
  printf '%s' "$FAKE_REPORT" > "$report"
fi
exit "\${FAKE_EXIT:-1}"
`,
  );
  chmodSync(path, 0o755);
  return { bin, behavior };
}

let nodeShim = null;

/** A PATH directory holding only a node symlink, independent of where the real gitleaks lives. */
function nodeShimDirectory() {
  if (nodeShim) {
    return nodeShim;
  }
  nodeShim = mkdtempSync(join(tmpdir(), "check-secrets-node-"));
  symlinkSync(process.execPath, join(nodeShim, "node"));
  return nodeShim;
}

function pathWithoutRealGitleaks() {
  return process.env.PATH.split(":")
    .filter((entry) => entry && !existsSync(join(entry, "gitleaks")))
    .join(":");
}

function run(dir, { bin, env = {} } = {}) {
  // Run through /bin/sh and expose node through a shim directory: on CI node and gitleaks can live
  // in different PATH entries of the same installation, and gitleaks must be absent here.
  const base = pathWithoutRealGitleaks();
  const path = [bin, nodeShimDirectory(), base].filter(Boolean).join(":");
  return spawnSync("/bin/sh", ["scripts/check-secrets.sh"], {
    cwd: dir,
    encoding: "utf8",
    env: { ...process.env, PATH: path, ...env },
  });
}

after(() => {
  if (nodeShim) {
    rmSync(nodeShim, { recursive: true, force: true });
  }
});

test("a clean repository passes without gitleaks installed", () => {
  const dir = repository({ "config/app.yml": "name: demo\n", "docs/guide.md": 'password: "123456"' });
  try {
    const result = run(dir);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /check-secrets: OK/);
    assert.match(result.stdout, /gitleaks not installed; skipping working-tree scan/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a plain-text YAML secret fails the literal scan", () => {
  const dir = repository({ "config/app.yml": 'spring:\n  password: "Sup3rSecretValue"\n' });
  try {
    const result = run(dir);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /FAIL possible plain-text secret literals/);
    assert.match(result.stderr, /app\.yml/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("raw Kubernetes stringData fails the manifest scan", () => {
  const dir = repository({
    "infra/k8s/base/secret.yaml": "kind: Secret\nstringData: {}\nmetadata: {}\n",
    "infra/k8s/base/nested.yaml": "kind: Secret\n  stringData:\n    key: value\n",
  });
  try {
    const result = run(dir);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /FAIL plain-text stringData/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a token in node_modules or another build directory does not fail the literal scan", () => {
  const dir = repository({
    "node_modules/pkg/fixture.yml": 'password: "NotARealSecretValue"\n',
    "backend/identity/target/application.yml": 'secret: "NotARealSecretValue"\n',
  });
  try {
    const result = run(dir);
    assert.equal(result.status, 0, result.stderr);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("gitleaks findings in tracked files fail and name the file and rule", () => {
  const dir = repository({ "config/app.yml": "name: demo\n" });
  const { bin } = fakeGitleaks(dir);
  try {
    spawnSync("git", ["add", "config/app.yml"], { cwd: dir });
    const result = run(dir, {
      bin,
      env: {
        FAKE_REPORT: JSON.stringify([
          { File: "./config/app.yml", StartLine: 4, RuleID: "awap-yaml-secret-assignment" },
        ]),
      },
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /config\/app\.yml:4 awap-yaml-secret-assignment/);
    assert.match(result.stderr, /FAIL gitleaks detected secrets in tracked files/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("gitleaks findings only in ignored build output pass", () => {
  const dir = repository({ "config/app.yml": "name: demo\n" });
  const { bin } = fakeGitleaks(dir);
  try {
    spawnSync("git", ["add", "config/app.yml"], { cwd: dir });
    const result = run(dir, {
      bin,
      env: {
        FAKE_REPORT: JSON.stringify([
          { File: "frontend/.next/cache/props.json", StartLine: 1, RuleID: "generic-api-key" },
        ]),
      },
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /check-secrets: OK/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a missing or malformed gitleaks report fails closed", () => {
  const dir = repository({ "config/app.yml": "name: demo\n" });
  const { bin } = fakeGitleaks(dir);
  try {
    const missing = run(dir, { bin, env: { FAKE_REPORT: "" } });
    assert.equal(missing.status, 1);
    assert.match(missing.stderr, /exited without writing a report/);

    const malformed = run(dir, { bin, env: { FAKE_REPORT: "{not-json" } });
    assert.equal(malformed.status, 1);
    assert.match(malformed.stderr, /not valid JSON/);

    const wrongShape = run(dir, { bin, env: { FAKE_REPORT: '{"findings": []}' } });
    assert.equal(wrongShape.status, 1);
    assert.match(wrongShape.stderr, /not an array/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
