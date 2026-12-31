// All documentation and compliance guards negative-fixture proof (issue 731).
//
// Runs every guard on the committed tree and then against a copied repository containing one
// controlled violation, asserting a non-zero exit and the specific broken path, control id or
// violation message. The copied tree skips build outputs, virtual environments and node_modules;
// every fixture is removed in a finally block and a failed cleanup is reported.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  cpSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, relative, resolve, sep } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const NOW = "2026-12-31";
const COPY_SKIP = new Set([
  ".git",
  "node_modules",
  ".venv",
  "target",
  ".next",
  "dist",
  "coverage",
  "__pycache__",
  ".pytest_cache",
  ".mypy_cache",
  ".ruff_cache",
  ".turbo",
  "playwright-report",
  "test-results",
]);

const GUARDS = {
  docsDrift: {
    name: "docs drift",
    kind: "node",
    file: "scripts/check-docs-drift.mjs",
    argsFor: (root) => ["--root", root],
    // Run from the repository root so the fixture is only read through the documented --root option.
    cwdFor: () => ROOT,
    okText: "docs drift: ok",
  },
  docLinks: {
    name: "doc links",
    kind: "node",
    file: "scripts/check-doc-links.mjs",
    argsFor: (root) => ["--root", root],
    okText: "all local links resolve",
  },
  fileSize: {
    name: "file size",
    kind: "node",
    file: "scripts/check-file-size.mjs",
    args: ["--check"],
    okText: "file size: ok",
  },
  compliance: {
    name: "compliance inventory",
    kind: "sh",
    file: "scripts/check-compliance.sh",
    envFor: (root) => ({ COMPLIANCE_ROOT: root }),
    okText: "check-compliance: OK",
  },
  kvkk: {
    name: "kvkk audit",
    kind: "node",
    file: "scripts/check-kvkk-audit.mjs",
    argsFor: (root) => ["--root", root, "--now", NOW],
    okText: "verified and the audit record is current",
  },
  iso: {
    name: "iso controls",
    kind: "node",
    file: "scripts/check-iso-controls.mjs",
    argsFor: (root) => ["--root", root, "--now", NOW],
    okText: "control(s) validated and the ISMS summary matches",
  },
  penetration: {
    name: "penetration report",
    kind: "node",
    file: "scripts/check-penetration-report.mjs",
    argsFor: (root) => ["--root", root],
    okText: "penetration-report: PT-2026-01 validated",
  },
  capability: {
    name: "capability matrix",
    kind: "node",
    file: "scripts/check-capability-matrix.mjs",
    argsFor: (root) => ["--root", root],
    okText: "Capability matrix check passed for 44 capabilities.",
  },
};

/** Copies the repository without build outputs, virtual environments or node_modules. */
export function copyRepo(source = ROOT) {
  const root = mkdtempSync(join(tmpdir(), "awap-docs-guards-"));
  cpSync(source, root, {
    recursive: true,
    verbatimSymlinks: true,
    filter: (path) => {
      const rel = relative(source, path);
      return rel === "" || !rel.split(sep).some((segment) => COPY_SKIP.has(segment));
    },
  });
  return root;
}

/** Removes a fixture and reports a cleanup failure instead of swallowing it. */
export function removeFixture(root, remove = rmSync) {
  try {
    remove(root, { recursive: true, force: true });
  } catch (error) {
    throw new Error(`docs guards fixture cleanup failed for ${root}: ${error.message}`);
  }
  if (existsSync(root)) {
    throw new Error(`docs guards fixture cleanup incomplete for ${root}`);
  }
}

function runGuard(guard, root = ROOT) {
  const args = guard.argsFor ? guard.argsFor(root) : (guard.args ?? []);
  const env = { PATH: process.env.PATH ?? "", ...(guard.envFor ? guard.envFor(root) : {}) };
  const cwd = guard.cwdFor ? guard.cwdFor(root) : root;
  const result =
    guard.kind === "sh"
      ? spawnSync("sh", [join(ROOT, guard.file)], { cwd, encoding: "utf8", env })
      : spawnSync(process.execPath, [join(ROOT, guard.file), ...args], {
          cwd,
          encoding: "utf8",
          env,
        });
  return {
    status: result.status,
    stdout: result.stdout ?? "",
    stderr: result.stderr ?? "",
    output: `${result.stdout ?? ""}\n${result.stderr ?? ""}`,
  };
}

function replaceOnce(search, replacement) {
  return (text) => {
    assert.ok(text.includes(search), `fixture mutation target is missing: ${search}`);
    return text.replace(search, replacement);
  };
}

function edit(root, path, mutate) {
  const file = join(root, path);
  const before = readFileSync(file, "utf8");
  const after = mutate(before);
  assert.notEqual(after, before, `fixture mutation changed nothing in ${path}`);
  writeFileSync(file, after, "utf8");
}

/** Runs one guard against a copied repository with one controlled violation. */
function assertGuardFails(guard, mutate, expected) {
  const root = copyRepo();
  try {
    mutate(root);
    const result = runGuard(guard, root);
    assert.notEqual(result.status, 0, `${guard.name} passed on a broken fixture\n${result.output}`);
    for (const needle of expected) {
      assert.ok(result.output.includes(needle), `${guard.name} output is missing "${needle}"\n${result.output}`);
    }
    return result;
  } finally {
    removeFixture(root);
  }
}

function assertGuardErrorsOnMissingInput(guard, removePath, expected) {
  const root = copyRepo();
  try {
    rmSync(join(root, removePath), { force: true });
    const result = runGuard(guard, root);
    assert.equal(result.status, 2, `${guard.name} must exit 2 on missing input\n${result.output}`);
    for (const needle of expected) {
      assert.ok(result.output.includes(needle), `${guard.name} output is missing "${needle}"\n${result.output}`);
    }
  } finally {
    removeFixture(root);
  }
}

test("docsGuardsAll.test.mjs runs every guard green on the committed tree", () => {
  for (const guard of Object.values(GUARDS)) {
    const result = runGuard(guard);
    assert.equal(result.status, 0, `${guard.name} failed on the committed tree\n${result.output}`);
    assert.ok(result.stdout.includes(guard.okText), `${guard.name} stdout is missing "${guard.okText}"\n${result.output}`);
  }
});

test("docsGuardsAll.test.mjs fails docs drift on an invalid capability status", () => {
  assertGuardFails(
    GUARDS.docsDrift,
    (root) =>
      edit(
        root,
        "README.md",
        replaceOnce(
          "| LangGraph agent graph on Python 3.15 (no LangChain meta-package) | Implemented |",
          "| LangGraph agent graph on Python 3.15 (no LangChain meta-package) | Shipped |",
        ),
      ),
    [
      'capability "LangGraph agent graph on Python 3.15 (no LangChain meta-package)": status "Shipped" is not one of',
    ],
  );
});

test("docsGuardsAll.test.mjs fails the link check on a broken local link", () => {
  assertGuardFails(
    GUARDS.docLinks,
    (root) => edit(root, "README.md", (text) => `${text}\n[Missing guide](docs/missing-guide.md)\n`),
    ["README.md -> docs/missing-guide.md: target does not exist"],
  );
});

test("docsGuardsAll.test.mjs fails the file size budget on an oversized file", () => {
  const relativePath = "backend/identity/src/main/java/com/awap/OversizedGuardFixture.java";
  assertGuardFails(
    GUARDS.fileSize,
    (root) => {
      mkdirSync(join(root, dirname(relativePath)), { recursive: true });
      const body = Array.from({ length: 501 }, (_, index) => `int field${index} = ${index};`);
      writeFileSync(join(root, relativePath), `${body.join("\n")}\n`, "utf8");
    },
    [`new oversized file: ${relativePath} has 501 countable lines (budget 500)`],
  );
});

test("docsGuardsAll.test.mjs fails the compliance inventory on a broken reference", () => {
  assertGuardFails(
    GUARDS.compliance,
    (root) =>
      edit(
        root,
        "docs/compliance-inventory.md",
        (text) => `${text}\nBroken reference: [missing](missing-compliance-evidence.md)\n`,
      ),
    ["check-compliance: FAIL referenced file missing:", "missing-compliance-evidence.md"],
  );
});

test("docsGuardsAll.test.mjs fails the kvkk audit on invalid front matter", () => {
  assertGuardFails(
    GUARDS.kvkk,
    (root) => edit(root, "docs/compliance/kvkk-gdpr-audit.md", replaceOnce("gaps: []", "gaps: [")),
    ["docs/compliance/kvkk-gdpr-audit.md: the front matter is not valid YAML"],
  );
});

test("docsGuardsAll.test.mjs fails the kvkk audit on an outdated review", () => {
  assertGuardFails(
    GUARDS.kvkk,
    (root) =>
      edit(
        root,
        "docs/compliance/kvkk-gdpr-audit.md",
        replaceOnce("reviewed_at: 2026-12-20", "reviewed_at: 2020-01-01"),
      ),
    [
      "docs/compliance/kvkk-gdpr-audit.md: the review is",
      "days old; the documented review cycle is 365 days",
    ],
  );
});

test("docsGuardsAll.test.mjs fails the kvkk audit on a missing evidence path", () => {
  assertGuardFails(
    GUARDS.kvkk,
    (root) =>
      edit(
        root,
        "docs/data-processing-inventory.md",
        replaceOnce(
          "`backend/identity/src/main/java/com/awap/identity/domain/User.java`",
          "`backend/identity/src/main/java/com/awap/identity/domain/Missing.java`",
        ),
      ),
    [
      'docs/data-processing-inventory.md: category "Identity data" evidence path does not exist: backend/identity/src/main/java/com/awap/identity/domain/Missing.java',
    ],
  );
});

test("docsGuardsAll.test.mjs fails the iso controls on an unknown status", () => {
  assertGuardFails(
    GUARDS.iso,
    (root) =>
      edit(
        root,
        "docs/compliance/iso27001-controls.yaml",
        replaceOnce("status: Implemented", "status: Done"),
      ),
    ['A.5.1: status "Done" is not one of Implemented, Partial, Planned, Inherited'],
  );
});

test("docsGuardsAll.test.mjs fails the iso controls on a duplicate control id", () => {
  assertGuardFails(
    GUARDS.iso,
    (root) =>
      edit(
        root,
        "docs/compliance/iso27001-controls.yaml",
        replaceOnce("  - id: A.5.2", "  - id: A.5.1"),
      ),
    ["checklist: duplicate control id A.5.1"],
  );
});

test("docsGuardsAll.test.mjs fails the iso controls on a missing evidence path", () => {
  assertGuardFails(
    GUARDS.iso,
    (root) =>
      edit(
        root,
        "docs/compliance/iso27001-controls.yaml",
        replaceOnce(
          'evidence: "scripts/check-docs-drift.mjs"',
          'evidence: "scripts/missing-evidence-guard.mjs"',
        ),
      ),
    ["A.5.1: evidence path does not exist: scripts/missing-evidence-guard.mjs"],
  );
});

test("docsGuardsAll.test.mjs fails the penetration report on an incomplete status", () => {
  assertGuardFails(
    GUARDS.penetration,
    (root) =>
      edit(
        root,
        "docs/penetration-test-report.md",
        replaceOnce("status: completed", "status: draft"),
      ),
    ['front matter status must be completed (got "draft")'],
  );
});

test("docsGuardsAll.test.mjs fails the capability matrix on an invalid status", () => {
  assertGuardFails(
    GUARDS.capability,
    (root) =>
      edit(
        root,
        "docs/ai-copilot.md",
        replaceOnce(
          "| COP-STATE | LangGraph owns only planning state; business state stays in the engine | Implemented |",
          "| COP-STATE | LangGraph owns only planning state; business state stays in the engine | Shipped |",
        ),
      ),
    ["docs/ai-copilot.md: COP-STATE has status 'Shipped' (expected Implemented, Partial, Planned)"],
  );
});

test("docsGuardsAll.test.mjs fails each guard with a clear error when its input is missing", () => {
  assertGuardErrorsOnMissingInput(GUARDS.compliance, "docs/compliance-inventory.md", [
    "check-compliance: ERROR inventory not readable:",
    "docs/compliance-inventory.md",
  ]);
  assertGuardErrorsOnMissingInput(GUARDS.kvkk, "docs/data-processing-inventory.md", [
    "kvkk-audit: cannot read",
    "docs/data-processing-inventory.md",
  ]);
  assertGuardErrorsOnMissingInput(GUARDS.iso, "docs/compliance/iso27001-controls.yaml", [
    "iso-controls: cannot read",
    "iso27001-controls.yaml",
  ]);
  assertGuardErrorsOnMissingInput(GUARDS.penetration, "docs/penetration-test-report.md", [
    "penetration-report: cannot read",
    "docs/penetration-test-report.md",
  ]);
  assertGuardErrorsOnMissingInput(GUARDS.capability, "docs/ai-copilot.md", [
    "docs/ai-copilot.md: document does not exist",
  ]);
});

test("docsGuardsAll.test.mjs reports a fixture cleanup failure", () => {
  const root = mkdtempSync(join(tmpdir(), "awap-docs-guards-cleanup-"));
  try {
    assert.throws(
      () =>
        removeFixture(root, () => {
          throw new Error("device busy");
        }),
      /docs guards fixture cleanup failed for .*device busy/,
    );
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
  const leftover = mkdtempSync(join(tmpdir(), "awap-docs-guards-leftover-"));
  try {
    assert.throws(() => removeFixture(leftover, () => {}), /fixture cleanup incomplete/);
  } finally {
    rmSync(leftover, { recursive: true, force: true });
  }
});
