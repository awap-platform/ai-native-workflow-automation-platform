// Release metadata and post-release verification contract tests (issue 735).
//
// The release PR must keep the manifest, package.json, release-please config and CHANGELOG in
// agreement, with one release section for the manifest version, a well-formed compare link and no
// duplicate entry. The post-release gate fails closed when the release token is missing, when the
// main CI run is not green, or when a signed SBOM asset (.cdx.json or .bundle) is missing or empty.

import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const REPO_URL = "https://github.com/awap-platform/ai-native-workflow-automation-platform";
const RELEASE_WORKFLOW = join(ROOT, ".github/workflows/release.yml");
const SBOM_ASSETS = ["backend.cdx.json", "frontend.cdx.json", "ai-layer.cdx.json", "awap-sbom.cdx.json"];
const SEMVER = /^(\d+)\.(\d+)\.(\d+)$/;

function compareVersions(left, right) {
  const a = left.split(".").map(Number);
  const b = right.split(".").map(Number);
  for (let index = 0; index < 3; index += 1) {
    const difference = (a[index] ?? 0) - (b[index] ?? 0);
    if (difference !== 0) {
      return difference;
    }
  }
  return 0;
}

/** Parses the released version headings of CHANGELOG.md in document order. */
export function parseChangelogHeadings(markdown) {
  const headings = [];
  for (const line of String(markdown ?? "").split(/\r?\n/)) {
    const match = /^## \[(\d+\.\d+\.\d+)\]\(([^)]+)\)(?:\s+\((\d{4}-\d{2}-\d{2})\))?$/.exec(line.trim());
    if (match) {
      headings.push({ version: match[1], link: match[2], date: match[3] ?? null });
    }
  }
  return headings;
}

/** Validates the release metadata files against each other. */
export function checkReleaseMetadata({ root = ROOT, exists = existsSync } = {}) {
  const violations = [];
  const read = (relativePath) => {
    try {
      return readFileSync(join(root, relativePath), "utf8");
    } catch (readError) {
      violations.push(`cannot read ${relativePath} (${readError.code ?? readError.message})`);
      return null;
    }
  };
  const manifestText = read(".release-please-manifest.json");
  const packageText = read("package.json");
  const configText = read("release-please-config.json");
  const changelog = read("CHANGELOG.md");
  if (violations.length > 0) {
    return violations;
  }

  let manifest;
  try {
    manifest = JSON.parse(manifestText);
  } catch (error) {
    violations.push(`.release-please-manifest.json: invalid JSON (${error.message})`);
  }
  let packageJson;
  try {
    packageJson = JSON.parse(packageText);
  } catch (error) {
    violations.push(`package.json: invalid JSON (${error.message})`);
  }
  let config;
  try {
    config = JSON.parse(configText);
  } catch (error) {
    violations.push(`release-please-config.json: invalid JSON (${error.message})`);
  }
  if (violations.length > 0) {
    return violations;
  }

  const version = manifest?.["."];
  if (typeof version !== "string" || !SEMVER.test(version)) {
    violations.push(
      `.release-please-manifest.json: "." must be a semantic version (found ${JSON.stringify(version)})`,
    );
    return violations;
  }
  if (packageJson.version !== version) {
    violations.push(
      `package.json: version ${JSON.stringify(packageJson.version)} does not match the manifest version ${version}`,
    );
  }
  const releasePackage = config?.packages?.["."];
  if (!releasePackage || typeof releasePackage !== "object") {
    violations.push('release-please-config.json: packages["."] is missing');
  } else {
    if (releasePackage["release-type"] !== "node") {
      violations.push(
        `release-please-config.json: packages["."] release-type must be node (found ${JSON.stringify(releasePackage["release-type"])})`,
      );
    }
    if (releasePackage["changelog-path"] !== "CHANGELOG.md") {
      violations.push(
        `release-please-config.json: packages["."] changelog-path must be CHANGELOG.md (found ${JSON.stringify(releasePackage["changelog-path"])})`,
      );
    }
  }
  if (
    typeof config?.["pull-request-title-pattern"] !== "string" ||
    !config["pull-request-title-pattern"].includes("${version}")
  ) {
    violations.push(
      "release-please-config.json: pull-request-title-pattern must include ${version}",
    );
  }

  const headings = parseChangelogHeadings(changelog);
  const matching = headings.filter((heading) => heading.version === version);
  if (matching.length === 0) {
    violations.push(`CHANGELOG.md: missing release section for ${version}`);
  }
  if (matching.length > 1) {
    violations.push(`CHANGELOG.md: duplicate release entry for ${version}`);
  }
  if (headings.length > 0 && headings[0].version !== version) {
    violations.push(
      `CHANGELOG.md: latest release section is ${headings[0].version} but .release-please-manifest.json says ${version}`,
    );
  }
  const expectedPrefix = `${REPO_URL}/compare/v`;
  const expectedSuffix = `...v${version}`;
  for (const heading of matching) {
    const link = heading.link;
    const previous =
      link.startsWith(expectedPrefix) && link.endsWith(expectedSuffix)
        ? link.slice(expectedPrefix.length, link.length - expectedSuffix.length)
        : null;
    if (previous === null || !SEMVER.test(previous)) {
      violations.push(
        `CHANGELOG.md: ${version} compare link must be ${REPO_URL}/compare/v<previous>...v${version} (found ${link})`,
      );
      continue;
    }
    if (compareVersions(previous, version) >= 0) {
      violations.push(
        `CHANGELOG.md: ${version} compare link previous tag v${previous} must be older than v${version}`,
      );
    }
  }
  return violations;
}

/** Evaluates the post-release gate: release token, main CI conclusion and signed SBOM assets. */
export function releaseGate({ secrets = {}, assets = [], mainCiConclusion = "success" } = {}) {
  const violations = [];
  const hasApp = Boolean(secrets.appId && secrets.privateKey);
  const hasToken = Boolean(secrets.token);
  if (!hasApp && !hasToken) {
    violations.push(
      "release token is missing: configure RELEASE_PLEASE_APP_ID and RELEASE_PLEASE_PRIVATE_KEY or RELEASE_PLEASE_TOKEN",
    );
  }
  if (mainCiConclusion !== "success") {
    violations.push(
      `main CI conclusion must be success (got ${JSON.stringify(mainCiConclusion ?? "none")})`,
    );
  }
  const byName = new Map(
    assets.map((asset) =>
      typeof asset === "string" ? [asset, 1] : [asset.name, asset.size ?? 1],
    ),
  );
  for (const base of SBOM_ASSETS) {
    for (const name of [base, `${base}.bundle`]) {
      if (!byName.has(name)) {
        violations.push(`release is missing signed asset ${name}`);
      } else if (!(Number(byName.get(name)) > 0)) {
        violations.push(`release asset ${name} is empty`);
      }
    }
  }
  return violations;
}

const FIXTURE = {
  ".release-please-manifest.json": `${JSON.stringify({ ".": "1.8.0" }, null, 2)}\n`,
  "package.json": `${JSON.stringify({ name: "awap", version: "1.8.0" }, null, 2)}\n`,
  "release-please-config.json": `${JSON.stringify(
    {
      "release-type": "node",
      "pull-request-title-pattern": "chore(release): release ${version}",
      packages: {
        ".": {
          "release-type": "node",
          "changelog-path": "CHANGELOG.md",
          "include-component-in-tag": false,
        },
      },
    },
    null,
    2,
  )}\n`,
  "CHANGELOG.md": [
    "# Changelog",
    "",
    "## [1.8.0](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0) (2026-12-31)",
    "",
    "### Features",
    "",
    "* **docs:** add release metadata guard",
    "",
    "## [1.7.1](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.0...v1.7.1) (2026-11-27)",
    "",
  ].join("\n"),
};

function fixture(overrides = {}) {
  const root = mkdtempSync(join(tmpdir(), "awap-release-meta-"));
  for (const [relativePath, contents] of Object.entries({ ...FIXTURE, ...overrides })) {
    if (contents === null) {
      continue;
    }
    const full = join(root, relativePath);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, contents, "utf8");
  }
  return root;
}

function check(overrides = {}) {
  const root = fixture(overrides);
  try {
    return checkReleaseMetadata({ root });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

const COMPLETE_ASSETS = SBOM_ASSETS.flatMap((base) => [
  { name: base, size: 100 },
  { name: `${base}.bundle`, size: 20 },
]);

test("release-metadata.test.mjs validates the committed release metadata", () => {
  assert.deepEqual(checkReleaseMetadata({ root: ROOT }), []);
  const manifest = JSON.parse(readFileSync(join(ROOT, ".release-please-manifest.json"), "utf8"));
  const headings = parseChangelogHeadings(readFileSync(join(ROOT, "CHANGELOG.md"), "utf8"));
  assert.equal(headings[0].version, manifest["."]);
  assert.deepEqual(check({}), []);
});

test("release-metadata.test.mjs accepts a consistent 1.8.0 fixture", () => {
  assert.deepEqual(check(), []);
  const headings = parseChangelogHeadings(FIXTURE["CHANGELOG.md"]);
  assert.equal(headings[0].version, "1.8.0");
  assert.equal(headings[0].link, `${REPO_URL}/compare/v1.7.1...v1.8.0`);
  assert.ok(parseChangelogHeadings("## [Unreleased]\n").length === 0);
});

test("release-metadata.test.mjs rejects a manifest, package and changelog version mismatch", () => {
  const missingSection = check({
    ".release-please-manifest.json": `${JSON.stringify({ ".": "1.8.0" })}\n`,
    "package.json": `${JSON.stringify({ name: "awap", version: "1.8.0" })}\n`,
    "CHANGELOG.md": FIXTURE["CHANGELOG.md"].replace(
      "## [1.8.0](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0) (2026-12-31)",
      "## [1.7.2](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.1...v1.7.2) (2026-12-31)",
    ),
  });
  assert.deepEqual(missingSection, [
    "CHANGELOG.md: missing release section for 1.8.0",
    "CHANGELOG.md: latest release section is 1.7.2 but .release-please-manifest.json says 1.8.0",
  ]);
  const packageMismatch = check({
    "package.json": `${JSON.stringify({ name: "awap", version: "1.7.1" })}\n`,
  });
  assert.deepEqual(packageMismatch, [
    'package.json: version "1.7.1" does not match the manifest version 1.8.0',
  ]);
  const configMismatch = check({
    "release-please-config.json": `${JSON.stringify(
      {
        "release-type": "node",
        "pull-request-title-pattern": "release",
        packages: { ".": { "release-type": "python", "changelog-path": "HISTORY.md" } },
      },
      null,
      2,
    )}\n`,
  });
  assert.deepEqual(configMismatch, [
    'release-please-config.json: packages["."] release-type must be node (found "python")',
    'release-please-config.json: packages["."] changelog-path must be CHANGELOG.md (found "HISTORY.md")',
    "release-please-config.json: pull-request-title-pattern must include ${version}",
  ]);
});

test("release-metadata.test.mjs rejects a missing release section, duplicate entry and broken compare link", () => {
  const changelogWithout180 = FIXTURE["CHANGELOG.md"].replace(/^## \[1\.8\.0\][\s\S]*?\n(?=## \[1\.7\.1\])/m, "");
  assert.deepEqual(check({ "CHANGELOG.md": `# Changelog\n\n${changelogWithout180.split("\n").slice(2).join("\n")}` }), [
    "CHANGELOG.md: missing release section for 1.8.0",
    "CHANGELOG.md: latest release section is 1.7.1 but .release-please-manifest.json says 1.8.0",
  ]);
  const duplicate = check({
    "CHANGELOG.md": FIXTURE["CHANGELOG.md"].replace(
      "## [1.7.1]",
      "## [1.8.0](https://github.com/awap-platform/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0) (2026-12-31)\n\n## [1.7.1]",
    ),
  });
  assert.deepEqual(duplicate, ["CHANGELOG.md: duplicate release entry for 1.8.0"]);
  const wrongHost = check({
    "CHANGELOG.md": FIXTURE["CHANGELOG.md"].replace(
      `${REPO_URL}/compare/v1.7.1...v1.8.0`,
      "https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0",
    ),
  });
  assert.deepEqual(wrongHost, [
    `CHANGELOG.md: 1.8.0 compare link must be ${REPO_URL}/compare/v<previous>...v1.8.0 (found https://github.com/koraysrn/ai-native-workflow-automation-platform/compare/v1.7.1...v1.8.0)`,
  ]);
  const brokenTarget = check({
    "CHANGELOG.md": FIXTURE["CHANGELOG.md"].replace("v1.7.1...v1.8.0", "v1.7.1...v1.8"),
  });
  assert.match(brokenTarget[0], /compare link must be/);
  const newerPrevious = check({
    "CHANGELOG.md": FIXTURE["CHANGELOG.md"].replace("v1.7.1...v1.8.0", "v1.9.0...v1.8.0"),
  });
  assert.deepEqual(newerPrevious, [
    "CHANGELOG.md: 1.8.0 compare link previous tag v1.9.0 must be older than v1.8.0",
  ]);
});

test("release-metadata.test.mjs rejects invalid and missing metadata inputs clearly", () => {
  const invalidJson = check({ ".release-please-manifest.json": "{broken" });
  assert.equal(invalidJson.length, 1);
  assert.match(invalidJson[0], /^\.release-please-manifest\.json: invalid JSON \(/);
  assert.deepEqual(check({ ".release-please-manifest.json": JSON.stringify({}) }), [
    '.release-please-manifest.json: "." must be a semantic version (found undefined)',
  ]);
  assert.deepEqual(check({ "package.json": null }), [
    "cannot read package.json (ENOENT)",
  ]);
  assert.deepEqual(check({ "release-please-config.json": null }), [
    "cannot read release-please-config.json (ENOENT)",
  ]);
  assert.deepEqual(check({ "CHANGELOG.md": null }), ["cannot read CHANGELOG.md (ENOENT)"]);
  assert.deepEqual(check({ "release-please-config.json": JSON.stringify({ packages: {} }) }), [
    'release-please-config.json: packages["."] is missing',
    "release-please-config.json: pull-request-title-pattern must include ${version}",
  ]);
});

test("release-metadata.test.mjs fails the post-release gate on missing secrets, CI failure and SBOM signatures", () => {
  assert.deepEqual(
    releaseGate({
      secrets: { appId: "1", privateKey: "key" },
      assets: COMPLETE_ASSETS,
      mainCiConclusion: "success",
    }),
    [],
  );
  assert.deepEqual(
    releaseGate({ secrets: { token: "token" }, assets: ["backend.cdx.json"], mainCiConclusion: "success" }),
    SBOM_ASSETS.flatMap((base) => [
      ...(base === "backend.cdx.json" ? [] : [`release is missing signed asset ${base}`]),
      `release is missing signed asset ${base}.bundle`,
    ]),
  );
  assert.deepEqual(releaseGate({ assets: COMPLETE_ASSETS }), [
    "release token is missing: configure RELEASE_PLEASE_APP_ID and RELEASE_PLEASE_PRIVATE_KEY or RELEASE_PLEASE_TOKEN",
  ]);
  const failedSignature = COMPLETE_ASSETS.map((asset) =>
    asset.name === "awap-sbom.cdx.json.bundle" ? { ...asset, size: 0 } : asset,
  );
  assert.deepEqual(
    releaseGate({ secrets: { token: "t" }, assets: failedSignature, mainCiConclusion: "failure" }),
    [
      "main CI conclusion must be success (got \"failure\")",
      "release asset awap-sbom.cdx.json.bundle is empty",
    ],
  );
  assert.deepEqual(
    releaseGate({ secrets: { token: "t" }, assets: COMPLETE_ASSETS, mainCiConclusion: null }),
    ['main CI conclusion must be success (got "none")'],
  );
});

test("release-metadata.test.mjs pins the release workflow signing and upload inside fail-closed steps", () => {
  const workflow = readFileSync(RELEASE_WORKFLOW, "utf8");
  assert.doesNotMatch(workflow, /continue-on-error:\s*true/);
  assert.match(workflow, /cosign sign-blob --yes --bundle "\$file\.bundle" "\$file"/);
  assert.match(workflow, /gh release upload "\$TAG_NAME" sbom\/\*\.cdx\.json sbom\/\*\.bundle --clobber/);
  assert.match(workflow, /node scripts\/release\/verify-ci-gate\.mjs/);
  assert.match(workflow, /node scripts\/release\/token-preflight\.mjs/);
  assert.match(workflow, /github\.event\.workflow_run\.conclusion == 'success'/);
  const signPosition = workflow.indexOf("cosign sign-blob");
  const attachPosition = workflow.indexOf("gh release upload");
  assert.ok(signPosition > 0 && attachPosition > signPosition);
});
