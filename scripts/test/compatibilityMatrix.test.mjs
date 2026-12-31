// Compatibility matrix consistency tests (issue 730).
//
// COMPATIBILITY.md is a claim about the real dependency set. These checks read COMPATIBILITY.md,
// ai-layer/pyproject.toml and ai-layer/uv.lock together and fail when the matrix claims a package
// that the project does not declare or the lock does not pin: the LangChain meta-package must stay
// "not installed" with the ADR-0009 link, LangGraph must match the pyproject pin and the lock, and
// langchain-core must be documented as a transitive dependency with the locked version.

import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import test from "node:test";

export const ADR_PATH = "docs/adr/0009-ai-langgraph-not-langchain.md";
const REQUIRED_HEADERS = ["component", "fixed version", "verified", "notes"];
const LINK_PATTERN = /\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g;

/** Parses the `## Fixed Versions` table: headers and rows keyed by lowercase column name. */
export function parseFixedVersions(markdown) {
  const rows = [];
  let headers = null;
  let inSection = false;
  for (const raw of markdown.split("\n")) {
    const line = raw.trim();
    if (/^##\s+Fixed Versions\b/i.test(line)) {
      inSection = true;
      headers = null;
      continue;
    }
    if (!inSection) {
      continue;
    }
    if (/^#{1,6}\s/.test(line)) {
      break;
    }
    if (!line.startsWith("|")) {
      if (headers) {
        break;
      }
      continue;
    }
    const cells = line
      .replace(/^\|/, "")
      .replace(/\|$/, "")
      .split("|")
      .map((cell) => cell.trim());
    if (!headers) {
      headers = cells.map((cell) => cell.toLowerCase());
      continue;
    }
    if (cells.every((cell) => /^:?-{2,}:?$/.test(cell))) {
      continue;
    }
    const row = {};
    headers.forEach((header, index) => {
      row[header] = cells[index] ?? "";
    });
    rows.push(row);
  }
  return { headers: headers ?? [], rows };
}

/** Parses the `[project].dependencies` entries into a name -> specifier map. */
export function projectDependencies(pyproject) {
  const block = /\bdependencies\s*=\s*\[([\s\S]*?)\]/.exec(pyproject);
  const dependencies = new Map();
  if (!block) {
    return dependencies;
  }
  for (const match of block[1].matchAll(/"([^"]+)"/g)) {
    const spec = match[1].trim();
    const nameMatch = /^([A-Za-z0-9_.-]+)\s*(.*)$/.exec(spec);
    if (nameMatch) {
      dependencies.set(nameMatch[1].toLowerCase(), nameMatch[2].trim());
    }
  }
  return dependencies;
}

/** Parses the `[[package]]` blocks of a uv lock file into name -> { version, dependencies }. */
export function lockPackages(lockText) {
  const packages = new Map();
  for (const block of lockText.split("[[package]]").slice(1)) {
    const name = /\bname\s*=\s*"([^"]+)"/.exec(block);
    const version = /\bversion\s*=\s*"([^"]+)"/.exec(block);
    if (!name || !version) {
      continue;
    }
    const list = /\bdependencies\s*=\s*\[([\s\S]*?)\]/.exec(block);
    const dependencies = new Set(
      list ? [...list[1].matchAll(/\{\s*name\s*=\s*"([^"]+)"/g)].map((entry) => entry[1]) : [],
    );
    packages.set(name[1], { version: version[1], dependencies });
  }
  return packages;
}

function links(cell) {
  return [...String(cell ?? "").matchAll(LINK_PATTERN)].map((match) => match[1]);
}

/** Checks the compatibility matrix against the project dependencies and the lock file. */
export function checkCompatibility({ root, exists = existsSync } = {}) {
  const violations = [];
  const read = (relativePath) => {
    try {
      return readFileSync(join(root, relativePath), "utf8");
    } catch (readError) {
      violations.push(`cannot read ${relativePath} (${readError.code ?? readError.message})`);
      return null;
    }
  };
  const compatibility = read("COMPATIBILITY.md");
  const pyproject = read("ai-layer/pyproject.toml");
  const lock = read("ai-layer/uv.lock");
  if (violations.length > 0) {
    return violations;
  }

  const { headers, rows } = parseFixedVersions(compatibility);
  if (rows.length === 0) {
    violations.push("COMPATIBILITY.md: no Fixed Versions table found");
    return violations;
  }
  for (const column of REQUIRED_HEADERS) {
    if (!headers.includes(column)) {
      violations.push(`COMPATIBILITY.md: Fixed Versions table is missing the '${column}' column`);
    }
  }
  if (violations.length > 0) {
    return violations;
  }
  const row = (name) => rows.find((candidate) => candidate.component.toLowerCase() === name);

  const langchainRow = row("langchain");
  if (!langchainRow) {
    violations.push("COMPATIBILITY.md: no LangChain row in the Fixed Versions table");
  } else {
    const claimed = langchainRow["fixed version"];
    if (!/not installed/i.test(claimed)) {
      violations.push(
        `COMPATIBILITY.md: LangChain row claims an installed version (found "${claimed}")`,
      );
    }
    if (!links(langchainRow.notes).includes(ADR_PATH)) {
      violations.push(`COMPATIBILITY.md: LangChain row must link ${ADR_PATH}`);
    } else if (!exists(join(root, ADR_PATH))) {
      violations.push(`COMPATIBILITY.md: LangChain row ADR link does not exist: ${ADR_PATH}`);
    }
  }

  const dependencies = projectDependencies(pyproject);
  if (dependencies.size === 0) {
    violations.push("ai-layer/pyproject.toml: no [project] dependencies found");
  }
  if (dependencies.has("langchain")) {
    violations.push(
      "ai-layer/pyproject.toml declares langchain but COMPATIBILITY.md says it is not installed",
    );
  }
  if (dependencies.has("langchain-core")) {
    violations.push(
      "ai-layer/pyproject.toml declares langchain-core; it must stay a transitive dependency of langgraph",
    );
  }
  if (!dependencies.has("langgraph")) {
    violations.push("ai-layer/pyproject.toml does not declare langgraph");
  }

  const packages = lockPackages(lock);
  if (packages.size === 0) {
    violations.push("ai-layer/uv.lock: no [[package]] entries found");
    return violations;
  }
  if (packages.has("langchain")) {
    violations.push("ai-layer/uv.lock contains the langchain meta-package");
  }

  const langgraphRow = row("langgraph");
  const langgraphLocked = packages.get("langgraph");
  if (!langgraphRow) {
    violations.push("COMPATIBILITY.md: no LangGraph row in the Fixed Versions table");
  }
  if (!langgraphLocked) {
    violations.push("ai-layer/uv.lock has no langgraph package");
  }
  if (langgraphRow && langgraphLocked) {
    const specifier = dependencies.get("langgraph") ?? "";
    const pin = /^==(\d+\.\d+\.\d+)$/.exec(specifier);
    if (!pin) {
      violations.push(
        `ai-layer/pyproject.toml must pin langgraph to an exact version (found "${specifier}")`,
      );
    } else if (pin[1] !== langgraphLocked.version) {
      violations.push(
        `ai-layer/pyproject.toml pins langgraph ${pin[1]} but ai-layer/uv.lock has ${langgraphLocked.version}`,
      );
    }
    const claimed = langgraphRow["fixed version"];
    if (claimed !== langgraphLocked.version) {
      violations.push(
        `COMPATIBILITY.md: LangGraph row says ${claimed} but ai-layer/uv.lock has ${langgraphLocked.version}`,
      );
    }
    if (!langgraphLocked.dependencies.has("langchain-core")) {
      violations.push(
        "ai-layer/uv.lock: langgraph no longer depends on langchain-core; update COMPATIBILITY.md",
      );
    }
  }

  const coreRow = row("langchain-core");
  const coreLocked = packages.get("langchain-core");
  if (!coreRow) {
    violations.push("COMPATIBILITY.md: no langchain-core row in the Fixed Versions table");
  }
  if (!coreLocked) {
    violations.push("ai-layer/uv.lock has no langchain-core package");
  }
  if (coreRow && coreLocked) {
    const claimed = coreRow["fixed version"];
    if (claimed !== coreLocked.version) {
      violations.push(
        `COMPATIBILITY.md: langchain-core row says ${claimed} but ai-layer/uv.lock has ${coreLocked.version}`,
      );
    }
  }
  return violations;
}

const GOOD_FILES = {
  "COMPATIBILITY.md": `# Compatibility Matrix

## Fixed Versions

| Component | Fixed Version | Verified | Notes |
|---|---|---|---|
| FastAPI | 0.135.x | yes | installed via \`uv\` from PyPI |
| LangChain | not installed | n/a | Removed on purpose (see [ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md)) |
| LangGraph | 1.3.6 | yes | installed via \`uv\` from PyPI; the 1.3.x line is pinned to \`==1.3.6\` in \`ai-layer/pyproject.toml\` |
| langchain-core | 1.9.7 | yes | transitive dependency of LangGraph, pinned only in \`ai-layer/uv.lock\` |
`,
  "ai-layer/pyproject.toml": `[project]
name = "awap-ai-layer"
version = "0.1.0"
dependencies = [
    "fastapi>=0.135",
    "langgraph==1.3.6",
]
`,
  "ai-layer/uv.lock": `version = 1

[[package]]
name = "awap-ai-layer"
version = "0.1.0"
dependencies = [
    { name = "fastapi" },
    { name = "langgraph" },
]

[[package]]
name = "langchain-core"
version = "1.9.7"
source = { registry = "https://pypi.org/simple" }

[[package]]
name = "langgraph"
version = "1.3.6"
source = { registry = "https://pypi.org/simple" }
dependencies = [
    { name = "langchain-core" },
]
`,
  [ADR_PATH]: "# ADR-0009: LangGraph, not the LangChain meta-package\n",
};

function fixture(overrides = {}) {
  const root = mkdtempSync(join(tmpdir(), "awap-compat-"));
  for (const [relativePath, contents] of Object.entries({ ...GOOD_FILES, ...overrides })) {
    if (contents === null) {
      continue;
    }
    const full = join(root, relativePath);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, contents, "utf8");
  }
  return root;
}

function check(overrides) {
  const root = fixture(overrides);
  try {
    return checkCompatibility({ root });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test("compatibilityMatrix.test.mjs reads the committed matrix against pyproject and uv.lock", () => {
  const violations = checkCompatibility({ root: resolve(import.meta.dirname, "../..") });
  assert.deepEqual(violations, []);
  const matrix = readFileSync(resolve(import.meta.dirname, "../../COMPATIBILITY.md"), "utf8");
  const { rows } = parseFixedVersions(matrix);
  const langchain = rows.find((row) => row.component === "LangChain");
  assert.equal(langchain["fixed version"], "not installed");
  assert.match(langchain.notes, /0009-ai-langgraph-not-langchain\.md/);
  const dependencies = projectDependencies(
    readFileSync(resolve(import.meta.dirname, "../../ai-layer/pyproject.toml"), "utf8"),
  );
  assert.equal(dependencies.get("langgraph"), "==1.3.6");
  assert.equal(dependencies.has("langchain"), false);
  const packages = lockPackages(readFileSync(resolve(import.meta.dirname, "../../ai-layer/uv.lock"), "utf8"));
  assert.equal(packages.get("langgraph")?.version, "1.3.6");
  assert.equal(packages.get("langchain-core")?.version, "1.9.7");
  assert.equal(packages.has("langchain"), false);
  assert.ok(packages.get("langgraph")?.dependencies.has("langchain-core"));
  const adr = readFileSync(resolve(import.meta.dirname, "../..", ADR_PATH), "utf8");
  assert.match(adr, /meta-package/);
  const versionMatrix = JSON.parse(
    readFileSync(resolve(import.meta.dirname, "../../scripts/version-matrix.json"), "utf8"),
  );
  assert.equal(versionMatrix.langchain, "not installed");
  assert.ok(packages.get("langgraph")?.version.startsWith(versionMatrix.langgraph));
});

test("compatibilityMatrix.test.mjs accepts the consistent fixture", () => {
  assert.deepEqual(check({}), []);
});

test("compatibilityMatrix.test.mjs fails a false installed LangChain row with the row name", () => {
  const violations = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(
      "| LangChain | not installed | n/a | Removed on purpose (see [ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md)) |",
      "| LangChain | 1.4.x | yes | installed via `uv` from PyPI |",
    ),
  });
  assert.ok(
    violations.includes(
      'COMPATIBILITY.md: LangChain row claims an installed version (found "1.4.x")',
    ),
    violations.join("\n"),
  );
  assert.ok(violations.some((error) => error.includes(`LangChain row must link ${ADR_PATH}`)));
});

test("compatibilityMatrix.test.mjs fails langchain or langchain-core added to pyproject", () => {
  const withLangchain = check({
    "ai-layer/pyproject.toml": GOOD_FILES["ai-layer/pyproject.toml"].replace(
      '    "langgraph==1.3.6",',
      '    "langchain>=1.4",\n    "langgraph==1.3.6",',
    ),
  });
  assert.deepEqual(withLangchain, [
    "ai-layer/pyproject.toml declares langchain but COMPATIBILITY.md says it is not installed",
  ]);
  const directCore = check({
    "ai-layer/pyproject.toml": GOOD_FILES["ai-layer/pyproject.toml"].replace(
      '    "langgraph==1.3.6",',
      '    "langchain-core==1.9.7",\n    "langgraph==1.3.6",',
    ),
  });
  assert.deepEqual(directCore, [
    "ai-layer/pyproject.toml declares langchain-core; it must stay a transitive dependency of langgraph",
  ]);
  const missing = check({
    "ai-layer/pyproject.toml": GOOD_FILES["ai-layer/pyproject.toml"].replace(
      '    "langgraph==1.3.6",\n',
      "",
    ),
  });
  assert.ok(missing.includes("ai-layer/pyproject.toml does not declare langgraph"));
});

test("compatibilityMatrix.test.mjs fails the langchain meta-package in the lock file", () => {
  const violations = check({
    "ai-layer/uv.lock": GOOD_FILES["ai-layer/uv.lock"].replace(
      '[[package]]\nname = "langchain-core"',
      '[[package]]\nname = "langchain"\nversion = "1.4.0"\ndependencies = [\n    { name = "langchain-core" },\n]\n\n[[package]]\nname = "langchain-core"',
    ),
  });
  assert.deepEqual(violations, ["ai-layer/uv.lock contains the langchain meta-package"]);
});

test("compatibilityMatrix.test.mjs requires the ADR-0009 link and a resolvable ADR file", () => {
  const noLink = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(
      "(see [ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md))",
      "(see ADR-0009)",
    ),
  });
  assert.deepEqual(noLink, [`COMPATIBILITY.md: LangChain row must link ${ADR_PATH}`]);
  const deadLink = check({ [ADR_PATH]: null });
  assert.deepEqual(deadLink, [
    `COMPATIBILITY.md: LangChain row ADR link does not exist: ${ADR_PATH}`,
  ]);
});

test("compatibilityMatrix.test.mjs fails a malformed table and a missing column", () => {
  const noTable = check({
    "COMPATIBILITY.md": "# Compatibility Matrix\n\nNo table here.\n",
  });
  assert.deepEqual(noTable, ["COMPATIBILITY.md: no Fixed Versions table found"]);
  const missingColumn = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(
      "| Component | Fixed Version | Verified | Notes |",
      "| Component | Fixed Version | Verified |",
    )
      .replace("|---|---|---|---|", "|---|---|---|")
      .replace(
        "| LangChain | not installed | n/a | Removed on purpose (see [ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md)) |",
        "| LangChain | not installed | n/a |",
      )
      .replace(/^\| LangGraph.*$/m, "| LangGraph | 1.3.6 | yes |")
      .replace(/^\| langchain-core.*$/m, "| langchain-core | 1.9.7 | yes |")
      .replace(/^\| FastAPI.*$/m, "| FastAPI | 0.135.x | yes |"),
  });
  assert.deepEqual(missingColumn, ["COMPATIBILITY.md: Fixed Versions table is missing the 'notes' column"]);
});

test("compatibilityMatrix.test.mjs fails when a required file cannot be read", () => {
  assert.deepEqual(check({ "COMPATIBILITY.md": null }), [
    "cannot read COMPATIBILITY.md (ENOENT)",
  ]);
  assert.deepEqual(check({ "ai-layer/pyproject.toml": null }), [
    "cannot read ai-layer/pyproject.toml (ENOENT)",
  ]);
  assert.deepEqual(check({ "ai-layer/uv.lock": null }), [
    "cannot read ai-layer/uv.lock (ENOENT)",
  ]);
});

test("compatibilityMatrix.test.mjs fails a LangGraph pin, lock or row mismatch", () => {
  const loosePin = check({
    "ai-layer/pyproject.toml": GOOD_FILES["ai-layer/pyproject.toml"].replace(
      '"langgraph==1.3.6"',
      '"langgraph>=1.3"',
    ),
  });
  assert.deepEqual(loosePin, [
    'ai-layer/pyproject.toml must pin langgraph to an exact version (found ">=1.3")',
  ]);
  const lockMismatch = check({
    "ai-layer/uv.lock": GOOD_FILES["ai-layer/uv.lock"].replace(
      'name = "langgraph"\nversion = "1.3.6"',
      'name = "langgraph"\nversion = "1.4.0"',
    ),
  });
  assert.deepEqual(lockMismatch, [
    "ai-layer/pyproject.toml pins langgraph 1.3.6 but ai-layer/uv.lock has 1.4.0",
    "COMPATIBILITY.md: LangGraph row says 1.3.6 but ai-layer/uv.lock has 1.4.0",
  ]);
  const rowMismatch = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(
      "| LangGraph | 1.3.6 |",
      "| LangGraph | 1.2.0 |",
    ),
  });
  assert.deepEqual(rowMismatch, [
    "COMPATIBILITY.md: LangGraph row says 1.2.0 but ai-layer/uv.lock has 1.3.6",
  ]);
  const noCoreDependency = check({
    "ai-layer/uv.lock": GOOD_FILES["ai-layer/uv.lock"].replace(
      "dependencies = [\n    { name = \"langchain-core\" },\n]",
      "dependencies = []",
    ),
  });
  assert.deepEqual(noCoreDependency, [
    "ai-layer/uv.lock: langgraph no longer depends on langchain-core; update COMPATIBILITY.md",
  ]);
});

test("compatibilityMatrix.test.mjs fails a missing row or package and a langchain-core mismatch", () => {
  const missingCoreRow = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(/^\| langchain-core.*\n/m, ""),
  });
  assert.deepEqual(missingCoreRow, [
    "COMPATIBILITY.md: no langchain-core row in the Fixed Versions table",
  ]);
  const coreMismatch = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(
      "| langchain-core | 1.9.7 |",
      "| langchain-core | 1.9.6 |",
    ),
  });
  assert.deepEqual(coreMismatch, [
    "COMPATIBILITY.md: langchain-core row says 1.9.6 but ai-layer/uv.lock has 1.9.7",
  ]);
  const missingCorePackage = check({
    "ai-layer/uv.lock": GOOD_FILES["ai-layer/uv.lock"].replace(
      '[[package]]\nname = "langchain-core"\nversion = "1.9.7"\nsource = { registry = "https://pypi.org/simple" }\n\n',
      "",
    ),
  });
  assert.deepEqual(missingCorePackage, ["ai-layer/uv.lock has no langchain-core package"]);
  const missingLangChainRow = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(/^\| LangChain.*\n/m, ""),
  });
  assert.ok(
    missingLangChainRow.includes("COMPATIBILITY.md: no LangChain row in the Fixed Versions table"),
  );
  const missingLangGraphRow = check({
    "COMPATIBILITY.md": GOOD_FILES["COMPATIBILITY.md"].replace(/^\| LangGraph.*\n/m, ""),
  });
  assert.ok(
    missingLangGraphRow.includes("COMPATIBILITY.md: no LangGraph row in the Fixed Versions table"),
  );
});

test("compatibilityMatrix.test.mjs rejects empty dependency and lock inputs", () => {
  const noDependencies = check({
    "ai-layer/pyproject.toml": '[project]\nname = "awap-ai-layer"\n',
  });
  assert.ok(
    noDependencies.includes("ai-layer/pyproject.toml: no [project] dependencies found"),
  );
  assert.ok(noDependencies.includes("ai-layer/pyproject.toml does not declare langgraph"));
  const emptyLock = check({
    "ai-layer/uv.lock": "version = 1\n",
  });
  assert.deepEqual(emptyLock, ["ai-layer/uv.lock: no [[package]] entries found"]);
  const noLanggraphPackage = check({
    "ai-layer/uv.lock": GOOD_FILES["ai-layer/uv.lock"].replace(
      '[[package]]\nname = "langgraph"\nversion = "1.3.6"\nsource = { registry = "https://pypi.org/simple" }\ndependencies = [\n    { name = "langchain-core" },\n]\n',
      "",
    ),
  });
  assert.ok(noLanggraphPackage.includes("ai-layer/uv.lock has no langgraph package"));
});
