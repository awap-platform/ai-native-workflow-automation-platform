import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { checkFile, consoleMethods, main, scan } from "../check-console-usage.mjs";

test("finds every console method, however spaced", () => {
  assert.deepEqual(consoleMethods("console.log('a'); console . warn('b'); console.error('c')"), [
    "log",
    "warn",
    "error",
  ]);
});

test("bans every console method in lib/", () => {
  assert.deepEqual(checkFile("lib/api/client.ts", "console.log('x')"), [
    "lib/api/client.ts: console.log is not allowed in lib/",
  ]);
  assert.deepEqual(checkFile("lib/format.ts", "console.error('x')"), [
    "lib/format.ts: console.error is not allowed in lib/",
  ]);
});

test("allows the monitoring module", () => {
  assert.deepEqual(checkFile("lib/monitoring.ts", "console.log('x')"), []);
});

test("allows warn, error and info in app/ and components/ only", () => {
  assert.deepEqual(checkFile("components/x.tsx", "console.error('x')"), []);
  assert.deepEqual(checkFile("app/api/rum/route.ts", "console.info('x')"), []);
  assert.deepEqual(checkFile("app/global-error.tsx", "console.log('x')"), [
    "app/global-error.tsx: console.log is not allowed in app/ or components/ " +
      "(warn, error and info only)",
  ]);
});

test("ignores tests and generated files", () => {
  assert.deepEqual(checkFile("lib/__tests__/x.test.ts", "console.log('x')"), []);
  assert.deepEqual(checkFile("lib/generated/api.d.ts", "console.log('x')"), []);
});

test("scans a tree and fails on a violation", () => {
  const root = mkdtempSync(join(tmpdir(), "console-policy-"));
  try {
    mkdirSync(join(root, "lib"), { recursive: true });
    mkdirSync(join(root, "components"), { recursive: true });
    writeFileSync(join(root, "lib", "api.ts"), "export const x = 1;\n");
    writeFileSync(join(root, "components", "ok.tsx"), "console.warn('fine');\n");
    assert.deepEqual(scan(root), []);

    writeFileSync(join(root, "lib", "api.ts"), "console.log('leak');\n");
    assert.equal(scan(root).length, 1);
    assert.equal(main(root), 1);

    writeFileSync(join(root, "lib", "api.ts"), "export const x = 1;\n");
    assert.equal(main(root), 0);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
