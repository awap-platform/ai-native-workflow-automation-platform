// Contribution and security policy tests (issue 732).
//
// CONTRIBUTING.md, SECURITY.md, CODEOWNERS and the README links are documentation contracts for
// external contributors and security researchers. These checks load all four files, require the
// documented sections, validate every local link and CODEOWNERS path, and reject secrets,
// placeholder values and malformed URLs.

import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

import { checkLinks } from "../check-doc-links.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
export const REPORTING_URL =
  "https://github.com/awap-platform/ai-native-workflow-automation-platform/security/advisories/new";
export const CONTRIBUTING_SECTIONS = [
  "Setup",
  "Branch naming",
  "Commit messages",
  "Pull request checklist",
  "Tests",
  "Documentation",
  "Database migrations",
];
export const SECURITY_SECTIONS = [
  "Supported versions",
  "Reporting a vulnerability",
  "Scope",
  "Response expectations",
  "Safe harbor",
];
export const REQUIRED_OWNED_PATHS = [
  "backend",
  "frontend",
  "ai-layer",
  "infra",
  ".github",
  "settings",
  "scripts/security",
];

const LINK_PATTERN = /\[[^\]]*\]\(([^)\s]+)(?:\s+"[^"]*")?\)/g;
const EXTERNAL_URL = /^https:\/\/[A-Za-z0-9.-]+\.[A-Za-z]{2,}(?:[/?#][^\s]*)?$/;
const EMAIL = /[A-Za-z0-9._%+-]+@[A-Za-z0-9-]+\.[A-Za-z]{2,}/;
const OWNER = /^@[A-Za-z0-9][A-Za-z0-9-]*(?:\/[A-Za-z0-9_.-]+)?$/;
const PLACEHOLDER = /\b(?:changeme|your[-_ ]?(?:token|secret|password)|todo[-_ ]?token|placeholder[-_ ]?(?:email|token|secret)|replace[-_ ]?me)\b/i;
const SECRET_PATTERNS = [
  { name: "GitHub token", pattern: /\bgh[pousr]_[A-Za-z0-9]{20,}\b/ },
  { name: "fine-grained GitHub token", pattern: /\bgithub_pat_[A-Za-z0-9_]{20,}\b/ },
  { name: "API secret key", pattern: /\bsk-[A-Za-z0-9]{16,}\b/ },
  { name: "AWS access key", pattern: /\bAKIA[0-9A-Z]{16}\b/ },
  { name: "private key", pattern: /-----BEGIN [A-Z ]*PRIVATE KEY-----/ },
  {
    name: "credential assignment",
    pattern: /\b(?:password|passwd|secret|api[_-]?key|token)\s*[:=]\s*["']?[A-Za-z0-9_/-]{8,}/i,
  },
];

/** Maps every level-two heading to its trimmed body text. */
export function splitSections(markdown) {
  const sections = new Map();
  let current = null;
  for (const line of String(markdown ?? "").split(/\r?\n/)) {
    const heading = /^##\s+(.+?)\s*$/.exec(line);
    if (heading) {
      current = heading[1];
      sections.set(current, []);
      continue;
    }
    if (/^#\s+/.test(line)) {
      current = null;
      continue;
    }
    if (current) {
      sections.get(current).push(line);
    }
  }
  return new Map([...sections].map(([heading, lines]) => [heading, lines.join("\n").trim()]));
}

/** Requires every named section to exist and carry content. */
export function checkSections(markdown, required, source) {
  const sections = splitSections(markdown);
  const violations = [];
  for (const heading of required) {
    if (!sections.has(heading)) {
      violations.push(`${source}: missing required section "## ${heading}"`);
    } else if (sections.get(heading) === "") {
      violations.push(`${source}: section "## ${heading}" is empty`);
    }
  }
  return violations;
}

/** Every Markdown link target in a document, in order. */
export function documentLinks(markdown) {
  return [...String(markdown ?? "").matchAll(LINK_PATTERN)].map((match) => match[1].trim());
}

/** Rejects e-mail addresses, secret literals and placeholder values in a policy document. */
export function checkNoSensitive(text, source) {
  const violations = [];
  if (EMAIL.test(text)) {
    violations.push(`${source}: contains an e-mail address; use the private advisory channel`);
  }
  for (const secret of SECRET_PATTERNS) {
    if (secret.pattern.test(text)) {
      violations.push(`${source}: contains ${secret.name}`);
    }
  }
  const placeholder = PLACEHOLDER.exec(text);
  if (placeholder) {
    violations.push(`${source}: contains placeholder text "${placeholder[0]}"`);
  }
  return violations;
}

/** Validates every Markdown link in a policy document: local targets exist, external links are https. */
export function checkDocLinks(markdown, { source, root, exists = existsSync }) {
  const violations = [];
  const base = dirname(join(root, source));
  for (const target of documentLinks(markdown)) {
    if (target.startsWith("#")) {
      continue;
    }
    if (/^[a-z][a-z0-9+.-]*:/i.test(target)) {
      if (/^mailto:/i.test(target)) {
        violations.push(`${source}: links to a mailto address; use the private advisory channel`);
      } else if (!EXTERNAL_URL.test(target)) {
        violations.push(`${source}: invalid external link: ${target}`);
      }
      continue;
    }
    const relativePath = target.split("#")[0];
    const resolved = resolve(base, relativePath);
    const insideRoot = resolved === root || resolved.startsWith(`${root}/`);
    const existsAtRoot = exists(relativePath);
    if (!insideRoot || !(existsAtRoot || exists(resolved))) {
      violations.push(`${source}: local link target does not exist: ${target}`);
    }
  }
  return violations;
}

/** Parses CODEOWNERS lines into { pattern, owners, line } entries. */
export function parseCodeOwners(text) {
  const entries = [];
  String(text ?? "")
    .split(/\r?\n/)
    .forEach((raw, index) => {
      const line = raw.trim();
      if (line === "" || line.startsWith("#")) {
        return;
      }
      const [pattern, ...owners] = line.split(/\s+/);
      entries.push({ pattern, owners, line: index + 1 });
    });
  return entries;
}

function ownedPath(pattern) {
  if (pattern === "*") {
    return "*";
  }
  return pattern.replace(/^\//, "").replace(/\/$/, "");
}

/** Validates CODEOWNERS syntax, ownership handles, literal paths and required area coverage. */
export function checkCodeOwners(text, { exists = existsSync } = {}) {
  const violations = [];
  const entries = parseCodeOwners(text);
  if (entries.length === 0) {
    violations.push("CODEOWNERS: no entries found");
    return violations;
  }
  for (const entry of entries) {
    if (entry.owners.length === 0) {
      violations.push(`CODEOWNERS: line ${entry.line} has no owner: ${entry.pattern}`);
    }
    for (const owner of entry.owners) {
      if (!OWNER.test(owner)) {
        violations.push(`CODEOWNERS: owner "${owner}" must be a GitHub user or team handle`);
      }
    }
    if (entry.pattern === "*") {
      continue;
    }
    if (/[*?[\]]/.test(entry.pattern)) {
      violations.push(
        `CODEOWNERS: pattern "${entry.pattern}" must be a literal path or the catch-all "*"`,
      );
      continue;
    }
    if (!exists(ownedPath(entry.pattern))) {
      violations.push(`CODEOWNERS: path does not exist: ${ownedPath(entry.pattern)}`);
    }
  }
  const paths = entries.map((entry) => ownedPath(entry.pattern));
  for (const required of REQUIRED_OWNED_PATHS) {
    if (!paths.some((path) => path === required || path.startsWith(`${required}/`))) {
      violations.push(`CODEOWNERS: no entry covers ${required}`);
    }
  }
  return violations;
}

/** Checks CONTRIBUTING.md, SECURITY.md, CODEOWNERS and the README links together. */
export function checkDocs({ root = ROOT, exists = existsSync } = {}) {
  const violations = [];
  const read = (relativePath) => {
    try {
      return readFileSync(join(root, relativePath), "utf8");
    } catch (readError) {
      violations.push(`cannot read ${relativePath} (${readError.code ?? readError.message})`);
      return null;
    }
  };
  const contributing = read("CONTRIBUTING.md");
  const security = read("SECURITY.md");
  const codeowners = read("CODEOWNERS");
  const readme = read("README.md");
  if (contributing !== null) {
    violations.push(...checkSections(contributing, CONTRIBUTING_SECTIONS, "CONTRIBUTING.md"));
    violations.push(...checkDocLinks(contributing, { source: "CONTRIBUTING.md", root, exists }));
    violations.push(...checkNoSensitive(contributing, "CONTRIBUTING.md"));
  }
  if (security !== null) {
    violations.push(...checkSections(security, SECURITY_SECTIONS, "SECURITY.md"));
    violations.push(...checkDocLinks(security, { source: "SECURITY.md", root, exists }));
    violations.push(...checkNoSensitive(security, "SECURITY.md"));
    if (!documentLinks(security).some((link) => link === REPORTING_URL)) {
      violations.push(
        `SECURITY.md: Reporting a vulnerability must link the GitHub private advisory form ${REPORTING_URL}`,
      );
    }
  }
  if (readme !== null) {
    for (const file of ["CONTRIBUTING.md", "SECURITY.md"]) {
      if (!readme.includes(`](${file})`)) {
        violations.push(`README.md: missing link to ${file}`);
      }
    }
  }
  if (codeowners !== null) {
    violations.push(...checkCodeOwners(codeowners, { exists }));
  }
  return violations;
}

const COMMITTED = {
  "CONTRIBUTING.md": readFileSync(join(ROOT, "CONTRIBUTING.md"), "utf8"),
  "SECURITY.md": readFileSync(join(ROOT, "SECURITY.md"), "utf8"),
  CODEOWNERS: readFileSync(join(ROOT, "CODEOWNERS"), "utf8"),
  "README.md": "# Readme\n\n[CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md)\n",
};

const FIXTURE_PATHS = new Set([
  "CONTRIBUTING.md",
  "SECURITY.md",
  "CODEOWNERS",
  "README.md",
  "CLAUDE.md",
  "COMPATIBILITY.md",
  "docs",
  "docs/adr",
  "docs/adr/",
  "docs/ci-gates.md",
  "docs/repository-governance.md",
  "docs/compliance/README.md",
  "backend",
  "frontend",
  "ai-layer",
  "infra",
  ".github",
  "settings",
  "scripts/security",
  "scripts/apply-branch-protection.sh",
  "scripts/scan-staged-secrets.mjs",
]);

function fixture(overrides = {}) {
  const root = mkdtempSync(join(tmpdir(), "awap-policy-docs-"));
  for (const [relativePath, contents] of Object.entries({ ...COMMITTED, ...overrides })) {
    if (contents === null) {
      continue;
    }
    const full = join(root, relativePath);
    mkdirSync(join(full, ".."), { recursive: true });
    writeFileSync(full, contents, "utf8");
  }
  return root;
}

function checkFixture(
  overrides = {},
  { exists = (path) => FIXTURE_PATHS.has(path) } = {},
) {
  const root = fixture(overrides);
  try {
    return checkDocs({ root, exists });
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

test("contributingSecurityDocs.test.mjs validates the committed policy documents", () => {
  assert.deepEqual(checkDocs({ root: ROOT }), []);
  const contributingSections = splitSections(COMMITTED["CONTRIBUTING.md"]);
  for (const heading of CONTRIBUTING_SECTIONS) {
    assert.ok(contributingSections.get(heading), `CONTRIBUTING.md section ${heading} is empty`);
  }
  const securitySections = splitSections(COMMITTED["SECURITY.md"]);
  for (const heading of SECURITY_SECTIONS) {
    assert.ok(securitySections.get(heading), `SECURITY.md section ${heading} is empty`);
  }
  assert.ok(documentLinks(COMMITTED["SECURITY.md"]).some((link) => link === REPORTING_URL));
  const entries = parseCodeOwners(COMMITTED.CODEOWNERS);
  assert.ok(entries.every((entry) => entry.owners.includes("@awap-platform/maintainers")));
  assert.deepEqual(checkLinks(ROOT).errors, []);
});

test("contributingSecurityDocs.test.mjs rejects a missing or empty required section", () => {
  const missing = checkFixture({
    "CONTRIBUTING.md": COMMITTED["CONTRIBUTING.md"].replace(
      "## Pull request checklist",
      "## Review notes",
    ),
  });
  assert.ok(
    missing.includes('CONTRIBUTING.md: missing required section "## Pull request checklist"'),
    missing.join("\n"),
  );
  const empty = checkFixture({
    "SECURITY.md": COMMITTED["SECURITY.md"].replace(
      /## Safe harbor\n[\s\S]*$/,
      "## Safe harbor\n\n## Next\n",
    ),
  });
  assert.ok(
    empty.includes('SECURITY.md: section "## Safe harbor" is empty'),
    empty.join("\n"),
  );
});

test("contributingSecurityDocs.test.mjs rejects a missing reporting channel", () => {
  const violations = checkFixture({
    "SECURITY.md": COMMITTED["SECURITY.md"].replace(
      REPORTING_URL,
      "https://github.com/awap-platform/ai-native-workflow-automation-platform/issues",
    ),
  });
  assert.deepEqual(violations, [
    `SECURITY.md: Reporting a vulnerability must link the GitHub private advisory form ${REPORTING_URL}`,
  ]);
  const mailto = checkFixture({
    "SECURITY.md": COMMITTED["SECURITY.md"].replace(
      REPORTING_URL,
      "mailto:security@example.com",
    ),
  });
  assert.ok(
    mailto.includes("SECURITY.md: contains an e-mail address; use the private advisory channel"),
    mailto.join("\n"),
  );
  assert.ok(
    mailto.includes("SECURITY.md: links to a mailto address; use the private advisory channel"),
    mailto.join("\n"),
  );
});

test("contributingSecurityDocs.test.mjs rejects dead, malformed and uncovered CODEOWNERS entries", () => {
  const deadPath = checkFixture(
    {},
    { exists: (path) => path !== "scripts/security" && FIXTURE_PATHS.has(path) },
  );
  assert.deepEqual(deadPath, ["CODEOWNERS: path does not exist: scripts/security"]);
  const badOwner = checkFixture({
    CODEOWNERS: COMMITTED.CODEOWNERS.replace(
      "/ai-layer/                           @awap-platform/maintainers",
      "/ai-layer/                           maintainers",
    ),
  });
  assert.deepEqual(badOwner, [
    'CODEOWNERS: owner "maintainers" must be a GitHub user or team handle',
  ]);
  const uncovered = checkFixture({
    CODEOWNERS: COMMITTED.CODEOWNERS.replace(
      "/frontend/                           @awap-platform/maintainers\n",
      "",
    ),
  });
  assert.deepEqual(uncovered, ["CODEOWNERS: no entry covers frontend"]);
  const wildcard = checkFixture({
    CODEOWNERS: `${COMMITTED.CODEOWNERS}\n/backend/src/*.java @awap-platform/maintainers\n`,
  });
  assert.ok(
    wildcard.includes(
      'CODEOWNERS: pattern "/backend/src/*.java" must be a literal path or the catch-all "*"',
    ),
    wildcard.join("\n"),
  );
  const noOwner = checkFixture({
    CODEOWNERS: COMMITTED.CODEOWNERS.replace(
      "/docs/                               @awap-platform/maintainers",
      "/docs/",
    ),
  });
  assert.ok(noOwner.join("\n").includes("CODEOWNERS: line "), noOwner.join("\n"));
  assert.ok(noOwner.join("\n").includes("has no owner: /docs/"), noOwner.join("\n"));
  assert.deepEqual(checkCodeOwners("# only a comment\n"), ["CODEOWNERS: no entries found"]);
});

test("contributingSecurityDocs.test.mjs rejects malformed URLs and dead local links", () => {
  const badUrl = checkFixture({
    "CONTRIBUTING.md": COMMITTED["CONTRIBUTING.md"].replace(
      "(docs/ci-gates.md)",
      "(htp://bad/url)",
    ),
  });
  assert.deepEqual(badUrl, ["CONTRIBUTING.md: invalid external link: htp://bad/url"]);
  const deadLink = checkFixture({
    "CONTRIBUTING.md": COMMITTED["CONTRIBUTING.md"].replace("(CLAUDE.md)", "(docs/missing.md)"),
  });
  assert.deepEqual(deadLink, [
    "CONTRIBUTING.md: local link target does not exist: docs/missing.md",
  ]);
  const missingReadmeLink = checkFixture({
    "README.md": "# Readme\n\n[CONTRIBUTING.md](CONTRIBUTING.md)\n",
  });
  assert.deepEqual(missingReadmeLink, ["README.md: missing link to SECURITY.md"]);
});

test("contributingSecurityDocs.test.mjs rejects secrets and placeholder values", () => {
  const ghpPrefix = "ghp_";
  const fakeToken = `${ghpPrefix}${"A".repeat(36)}`;
  const token = checkFixture({
    "CONTRIBUTING.md": `${COMMITTED["CONTRIBUTING.md"]}\n${fakeToken}\n`,
  });
  assert.ok(token.includes("CONTRIBUTING.md: contains GitHub token"), token.join("\n"));
  const assignment = checkFixture({
    "SECURITY.md": `${COMMITTED["SECURITY.md"]}\napi_key = "supersecret123"\n`,
  });
  assert.ok(
    assignment.includes("SECURITY.md: contains credential assignment"),
    assignment.join("\n"),
  );
  const placeholder = checkFixture({
    "CONTRIBUTING.md": `${COMMITTED["CONTRIBUTING.md"]}\nUse your-token for local tests.\n`,
  });
  assert.ok(
    placeholder.includes('CONTRIBUTING.md: contains placeholder text "your-token"'),
    placeholder.join("\n"),
  );
});

test("contributingSecurityDocs.test.mjs fails the link checker on a broken policy link", () => {
  const root = mkdtempSync(join(tmpdir(), "awap-policy-links-"));
  try {
    writeFileSync(join(root, "CONTRIBUTING.md"), "See [missing](docs/missing.md).\n", "utf8");
    const { errors } = checkLinks(root);
    assert.equal(errors.length, 1);
    assert.match(errors[0], /CONTRIBUTING\.md -> docs\/missing\.md: target does not exist/);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
});

test("contributingSecurityDocs.test.mjs fails with clear errors when policy files are missing", () => {
  assert.deepEqual(checkFixture({ "CONTRIBUTING.md": null }), [
    "cannot read CONTRIBUTING.md (ENOENT)",
  ]);
  assert.deepEqual(checkFixture({ "SECURITY.md": null }), ["cannot read SECURITY.md (ENOENT)"]);
  assert.deepEqual(checkFixture({ CODEOWNERS: null }), ["cannot read CODEOWNERS (ENOENT)"]);
  assert.deepEqual(checkFixture({ "README.md": null }), ["cannot read README.md (ENOENT)"]);
});
