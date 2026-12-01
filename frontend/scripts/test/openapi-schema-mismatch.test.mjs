// Issue #412: the generated OpenAPI types must make an incompatible schema
// change a compile error at the call site. The test compiles a valid fixture
// and a deliberately mismatched fixture with the same `tsc` used by
// `pnpm typecheck`, and asserts that only the mismatched one fails.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const FRONTEND = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../..");
const GENERATED = path.join(FRONTEND, "lib/generated/api");
const TSC = path.join(FRONTEND, "node_modules/.bin/tsc");

async function compile(source) {
  const dir = await mkdtemp(path.join(FRONTEND, ".typecheck-mismatch-"));
  try {
    const relative = path.relative(dir, GENERATED).split(path.sep).join("/");
    const specifier = relative.startsWith(".") ? relative : `./${relative}`;
    const file = path.join(dir, "fixture.ts");
    await writeFile(file, source.replaceAll("__SPECIFIER__", specifier), "utf8");
    const result = spawnSync(
      TSC,
      ["--noEmit", "--strict", "--skipLibCheck", "--ignoreConfig", file],
      {
        cwd: FRONTEND,
        encoding: "utf8",
      },
    );
    return {
      status: result.status,
      output: `${result.stdout ?? ""}${result.stderr ?? ""}`,
    };
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
}

test("a valid schema use compiles against the generated types", async () => {
  const result = await compile(`
    import type { components } from "__SPECIFIER__";
    type ProblemDetails = components["schemas"]["ProblemDetails"];
    const problem: ProblemDetails = {
      type: "https://awap.dev/errors/AWAP-COMMON-0002",
      title: "Request validation failed.",
      status: 400,
      detail: "One or more request fields are invalid.",
    };
    void problem;
  `);
  assert.equal(result.status, 0, result.output);
});

test("a removed property or changed type fails the frontend typecheck", async () => {
  const result = await compile(`
    import type { components } from "__SPECIFIER__";
    type Task = components["schemas"]["TaskResponse"];
    const removedField: Task = { removedField: "renamed in the backend" };
    const wrongType: Task = { version: "not-a-number" };
    void removedField;
    void wrongType;
  `);
  assert.notEqual(result.status, 0, "a schema mismatch must fail tsc");
  assert.match(result.output, /removedField|not-a-number|not assignable/i);
});
