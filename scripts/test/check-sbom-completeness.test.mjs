// SBOM completeness gate fixtures (issue #526).
//
// T34-H01/H02: a complete SBOM exits 0 and every expected purl is found.
// T34-N01..N05: a missing/empty/malformed/wrong-schema input is exit 2, a missing module or an
// expired allowlist entry is exit 1 and names the component.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import {
  checkCompleteness,
  expectedInventory,
  parseDockerfileStages,
  parsePom,
} from "../ci/check-sbom-completeness.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");

function write(root, relativePath, contents) {
  const full = join(root, relativePath);
  mkdirSync(dirname(full), { recursive: true });
  writeFileSync(full, contents, "utf8");
  return full;
}

/** A build tree with one reactor and three multi-stage Dockerfiles. */
function buildTree(prefix = "awap-sbom-tree-") {
  const root = mkdtempSync(join(tmpdir(), prefix));
  write(
    root,
    "backend/pom.xml",
    `<project><groupId>com.awap</groupId><artifactId>awap-backend</artifactId>
      <modules><module>common</module><module>identity</module></modules>
      <dependencies><dependency><artifactId>not-a-module</artifactId></dependency></dependencies>
    </project>`,
  );
  write(
    root,
    "backend/common/pom.xml",
    `<project><parent><groupId>org.springframework.boot</groupId><artifactId>parent</artifactId></parent>
      <groupId>com.awap</groupId><artifactId>awap-common</artifactId></project>`,
  );
  write(
    root,
    "backend/identity/pom.xml",
    `<project><parent><groupId>com.awap</groupId><artifactId>awap-backend</artifactId></parent>
      <artifactId>awap-identity</artifactId></project>`,
  );
  write(root, "backend/Dockerfile", "FROM maven:3.10 AS build\nFROM eclipse-temurin:25-jre\n");
  write(root, "frontend/Dockerfile", "FROM node:26 AS builder\nFROM node:26-alpine AS runner\n");
  write(root, "ai-layer/Dockerfile", "FROM python:3.15 AS builder\nFROM python:3.15-slim\n");
  return root;
}

function bom(components) {
  return {
    bomFormat: "CycloneDX",
    specVersion: "1.6",
    components,
  };
}

const COMMON = { purl: "pkg:maven/com.awap/awap-common@0.0.1-SNAPSHOT?type=jar", name: "awap-common" };
const IDENTITY = {
  purl: "pkg:maven/com.awap/awap-identity@0.0.1-SNAPSHOT?type=jar",
  name: "awap-identity",
};
const NPM = { purl: "pkg:npm/react@19.0.0", name: "react" };
const PYPI = { purl: "pkg:pypi/fastapi@0.115.0", name: "fastapi" };

function run(args) {
  const result = spawnSync(process.execPath, args, { cwd: ROOT, encoding: "utf8" });
  return { status: result.status, output: `${result.stdout ?? ""}${result.stderr ?? ""}` };
}

test("the expectation is derived from the reactor and the Dockerfile stages", () => {
  const root = buildTree();
  const inventory = expectedInventory({ root });

  assert.deepEqual(
    inventory.modules.map((module) => module.artifactId),
    ["awap-common", "awap-identity"],
  );
  assert.equal(inventory.modules[0].purlPrefix, "pkg:maven/com.awap/awap-common");
  // A dependency in <dependencies> is never mistaken for a module.
  assert.ok(!inventory.modules.some((module) => module.artifactId === "not-a-module"));
  assert.deepEqual(Object.keys(inventory.imageStages), [
    "backend/Dockerfile",
    "frontend/Dockerfile",
    "ai-layer/Dockerfile",
  ]);
});

test("parsePom separates coordinates from modules and nested blocks", () => {
  const parsed = parsePom(
    `<project><parent><groupId>p</groupId><artifactId>p</artifactId></parent>
     <groupId>g</groupId><artifactId>a</artifactId>
     <modules><module>m1</module></modules>
     <build><plugins><plugin><artifactId>plugin</artifactId></plugin></plugins></build></project>`,
  );
  assert.equal(parsed.groupId, "g");
  assert.equal(parsed.artifactId, "a");
  assert.deepEqual(parsed.modules, ["m1"]);
});

test("parseDockerfileStages reads named and unnamed stages", () => {
  const stages = parseDockerfileStages("FROM a AS one\nRUN x\nFROM b\n");
  assert.deepEqual(
    stages.map((stage) => stage.name ?? `stage-${stage.index}`),
    ["one", "stage-1"],
  );
});

test("T34-H01/H02: a complete inventory passes and reports the counts", () => {
  const root = buildTree();
  const expected = expectedInventory({ root });
  assert.deepEqual(checkCompleteness(bom([COMMON, IDENTITY, NPM, PYPI]), expected), []);
});

test("T34-N03: one module missing is a finding that names the purl", () => {
  const root = buildTree();
  const expected = expectedInventory({ root });
  const errors = checkCompleteness(bom([COMMON, NPM, PYPI]), expected);
  assert.equal(errors.length, 1);
  assert.match(errors[0], /pkg:maven\/com\.awap\/awap-identity/);
});

test("a layer with no matching ecosystem is a finding", () => {
  const root = buildTree();
  const expected = expectedInventory({ root });
  const errors = checkCompleteness(bom([COMMON, IDENTITY, NPM]), expected);
  assert.ok(errors.some((error) => error.includes("ai-layer layer")));
});

test("T34-N05: an expired allowlist entry is a finding naming the entry", () => {
  const root = buildTree();
  const expected = {
    ...expectedInventory({ root }),
    allow: [
      { artifactId: "awap-identity", reason: "temporary", expiresAt: "2020-01-01T00:00:00.000Z" },
    ],
  };
  const errors = checkCompleteness(bom([COMMON, NPM, PYPI]), expected, new Date("2026-12-11"));
  assert.ok(errors.some((error) => error.includes("allowlist entry awap-identity expired")));
  // The waived module itself is not reported, only the expired waiver.
  assert.ok(!errors.some((error) => error.includes("SBOM is missing component")));
});

test("an unexpired allowlist entry waives the module but needs a reason", () => {
  const root = buildTree();
  const base = expectedInventory({ root });
  const waived = {
    ...base,
    allow: [
      { artifactId: "awap-identity", reason: "split out", expiresAt: "2030-01-01T00:00:00.000Z" },
    ],
  };
  assert.deepEqual(checkCompleteness(bom([COMMON, NPM, PYPI]), waived), []);

  const unexplained = {
    ...base,
    allow: [{ artifactId: "awap-identity", expiresAt: "2030-01-01T00:00:00.000Z" }],
  };
  assert.ok(
    checkCompleteness(bom([COMMON, NPM, PYPI]), unexplained).some((error) =>
      error.includes("has no reason"),
    ),
  );
});

test("CLI: complete, missing module, and undecidable inputs follow the exit contract", () => {
  const root = buildTree();
  const expectedPath = join(root, "expected.json");
  const emit = run(["scripts/ci/check-sbom-completeness.mjs", "--root", root, "--emit", expectedPath]);
  assert.equal(emit.status, 0, emit.output);

  const complete = write(root, "complete.json", JSON.stringify(bom([COMMON, IDENTITY, NPM, PYPI])));
  const incomplete = write(root, "incomplete.json", JSON.stringify(bom([COMMON, NPM, PYPI])));
  const empty = write(root, "empty.json", JSON.stringify(bom([])));
  const malformed = write(root, "malformed.json", "{ nope");
  const wrongSchema = write(root, "schema.json", JSON.stringify([{ purl: COMMON.purl }]));
  write(root, "empty-expected.json", JSON.stringify({ modules: [], layers: [] }));

  const args = (file, expected = expectedPath) => [
    "scripts/ci/check-sbom-completeness.mjs",
    "--bom",
    join(root, file),
    "--expected",
    expected,
  ];

  assert.equal(run(args("complete.json")).status, 0);
  const missingModule = run(args("incomplete.json"));
  assert.equal(missingModule.status, 1);
  assert.match(missingModule.output, /::error title=SBOM%20completeness::/);

  assert.equal(run(args("empty.json")).status, 2);
  assert.equal(run(args("malformed.json")).status, 2);
  assert.equal(run(args("schema.json")).status, 2);
  assert.equal(run(args("absent.json")).status, 2);
  assert.equal(run(args("complete.json", join(root, "empty-expected.json"))).status, 2);
  // The fixtures above are only there to be read.
  assert.ok([complete, incomplete, empty, malformed, wrongSchema].every(Boolean));
});

test("CLI: a missing Dockerfile is an undecidable input, not a pass", () => {
  const root = buildTree();
  const result = run([
    "scripts/ci/check-sbom-completeness.mjs",
    "--root",
    root,
    "--dockerfile",
    "backend/absent.Dockerfile",
    "--emit",
    join(root, "expected-2.json"),
  ]);
  assert.equal(result.status, 2);
  assert.match(result.output, /cannot read/);
});
