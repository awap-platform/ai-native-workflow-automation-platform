import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import {
  check,
  governanceGapIssues,
  localLinks,
  main,
  validateCapabilities,
  validateGapCell,
  validateGovernance,
  validateVersions,
} from "../check-docs-drift.mjs";

const MATRIX = {
  java: "25",
  springBoot: "4.1.1",
  maven: "3.9",
  typescript: "7.0.2",
  next: "16.4",
  react: "19.3",
  node: "24",
  pnpm: "12",
  python: "3.15",
  fastapi: "0.135",
  langchain: "1.4",
  langgraph: "1.2",
};

function capabilityDoc(row) {
  return `# Readme\n\n## AI layer capabilities\n\n| Capability | Status | Implementation | Proof |\n|---|---|---|---|\n${row}\n\n## Next\n`;
}

const GOOD_ROW =
  "| Health | Implemented | [`Health`](backend/Health.java) | [`Test`](backend/HealthTest.java) |";

test("localLinks skips external URLs and anchors", () => {
  assert.deepEqual(
    localLinks("[a](docs/a.md) [b](https://example.com) [c](#anchor) [d](x.md#sec)"),
    ["docs/a.md", "x.md"],
  );
});

test("a capability row with a closed status and two live links passes", () => {
  assert.deepEqual(validateCapabilities(capabilityDoc(GOOD_ROW), () => true), []);
});

test("an unknown status fails", () => {
  const violations = validateCapabilities(
    capabilityDoc("| Health | Done | [`Health`](backend/Health.java) | [`Test`](backend/HealthTest.java) |"),
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /status "Done" is not one of/);
});

test("a row without a proof link fails", () => {
  const violations = validateCapabilities(
    capabilityDoc("| Health | Implemented | [`Health`](backend/Health.java) | none |"),
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /needs a link to the implementation and to its proof/);
});

test("a dead link fails", () => {
  const violations = validateCapabilities(capabilityDoc(GOOD_ROW), (path) => path.endsWith("Test.java"));
  assert.equal(violations.length, 1);
  assert.match(violations[0], /does not exist: backend\/Health.java/);
});

const GOVERNANCE_HEADER =
  "# Governance & Verification Rules\n\n| Rule Group | Verification Tool | Enforced by | Gap |\n|---|---|---|---|\n";

test("a governance row with a link and an explicit gap passes", () => {
  assert.deepEqual(
    validateGovernance(
      `${GOVERNANCE_HEADER}| Architecture | ArchUnit | [\`ci.yml\`](.github/workflows/ci.yml) | None |\n`,
      () => true,
    ),
    [],
  );
});

test("a governance row without a verification link fails", () => {
  const violations = validateGovernance(
    `${GOVERNANCE_HEADER}| Architecture | ArchUnit | manual | None |\n`,
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /no link to the verification surface/);
});

test("a governance row without a gap statement fails", () => {
  const violations = validateGovernance(
    `${GOVERNANCE_HEADER}| Architecture | ArchUnit | [\`ci.yml\`](.github/workflows/ci.yml) |  |\n`,
    () => true,
  );
  assert.equal(violations.length, 1);
  assert.match(violations[0], /Gap cell must say/);
});

test("a governance gap cell accepts None, an issue reference or a tracked file link", () => {
  for (const gap of [
    "None",
    "#123",
    "tracked in #123",
    "[#123](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/123)",
    "prevention is review-only — see [`secret-rotation.md`](docs/secret-rotation.md); tracked in #606",
  ]) {
    assert.deepEqual(
      validateGapCell(gap, () => true),
      [],
      gap,
    );
  }
});

test("a plain sentence, uppercase none, malformed issue and dead link in a gap cell fail", () => {
  assert.match(
    validateGapCell("covered later", () => true).join(" "),
    /must be exactly "None" or link a tracking issue/,
  );
  assert.match(
    validateGapCell("none", () => true).join(" "),
    /must be exactly "None" \(capitalised/,
  );
  assert.match(
    validateGapCell("None — see [`x.md`](docs/x.md)", () => true).join(" "),
    /must be exactly "None" \(capitalised/,
  );
  assert.match(validateGapCell("tracked in #12x", () => true).join(" "), /malformed issue reference/);
  assert.match(validateGapCell("#", () => true).join(" "), /malformed issue reference/);
  assert.match(
    validateGapCell("see [`gone.md`](docs/gone.md)", (path) => path !== "docs/gone.md").join(" "),
    /links a missing tracked file: docs\/gone\.md/,
  );
});

test("governanceGapIssues lists the tracked issue numbers from the table", () => {
  const markdown = `${GOVERNANCE_HEADER}| A | x | [\`ci.yml\`](.github/workflows/ci.yml) | None |\n| B | x | [\`ci.yml\`](.github/workflows/ci.yml) | tracked in #606 and [#12](https://x/12) |\n`;
  assert.deepEqual(governanceGapIssues(markdown), [12, 606]);
});

function compatibilityDoc(overrides = {}) {
  const values = { ...MATRIX, ...overrides };
  return `# Compatibility\n\n| Component | Fixed Version | Verified | Notes |\n|---|---|---|---|\n| Java | ${values.java} (LTS, Temurin) | ok | |\n| Spring Boot | ${values.springBoot} | ok | |\n| Maven | ${values.maven}.x | ok | |\n| TypeScript | ${values.typescript} | ok | |\n| Next.js | ${values.next}.x | ok | |\n| React | ${values.react}.x | ok | |\n| Node.js | ${values.node} LTS | ok | |\n| pnpm | ${values.pnpm}.x | ok | |\n| Python | ${values.python}.x | ok | |\n| FastAPI | ${values.fastapi}.x | ok | |\n| LangChain | ${values.langchain}.x | ok | |\n| LangGraph | ${values.langgraph}.x | ok | |\n`;
}

test("agreeing version documents pass", () => {
  assert.deepEqual(
    validateVersions(MATRIX, {
      compatibility: compatibilityDoc(),
      readme: "Java 25, Spring Boot 4.1.1, Python 3.15",
      claude: "Java 25 and Python 3.15",
    }),
    [],
  );
});

test("a version mismatch fails", () => {
  const violations = validateVersions(MATRIX, {
    compatibility: compatibilityDoc({ java: "21" }),
    readme: "Java 25, Spring Boot 4.1.1, Python 3.15",
    claude: "Java 25 and Python 3.15",
  });
  assert.equal(violations.length, 1);
  assert.match(violations[0], /"Java" says "21 \(LTS, Temurin\)"/);
});

test("a missing canonical version string in README fails", () => {
  const violations = validateVersions(MATRIX, {
    compatibility: compatibilityDoc(),
    readme: "Java 25",
    claude: "Java 25 and Python 3.15",
  });
  assert.equal(violations.length, 2);
  assert.ok(violations.every((entry) => entry.startsWith("README.md")));
});

test("check and main scan a real tree", () => {
  const root = mkdtempSync(join(tmpdir(), "docs-drift-"));
  try {
    mkdirSync(join(root, "scripts"), { recursive: true });
    mkdirSync(join(root, "backend"), { recursive: true });
    mkdirSync(join(root, ".github", "workflows"), { recursive: true });
    writeFileSync(join(root, "backend", "Health.java"), "");
    writeFileSync(join(root, "backend", "HealthTest.java"), "");
    writeFileSync(join(root, ".github", "workflows", "ci.yml"), "");
    writeFileSync(join(root, "scripts", "version-matrix.json"), JSON.stringify(MATRIX));
    writeFileSync(join(root, "README.md"), capabilityDoc(GOOD_ROW).replace("# Readme", "# Readme\nJava 25 Spring Boot 4.1.1 Python 3.15"));
    writeFileSync(
      join(root, "CLAUDE.md"),
      `# Claude\n\nJava 25 and Python 3.15\n\n${GOVERNANCE_HEADER}| Architecture | ArchUnit | [\`ci.yml\`](.github/workflows/ci.yml) | None |\n`,
    );
    writeFileSync(join(root, "COMPATIBILITY.md"), compatibilityDoc());

    assert.deepEqual(check(root), []);
    assert.equal(main([], root), 0);

    writeFileSync(join(root, "backend", "Health.java"), "changed");
    rmSync(join(root, "backend", "Health.java"));
    assert.equal(main([], root), 1);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});
