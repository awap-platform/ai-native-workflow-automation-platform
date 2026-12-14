#!/usr/bin/env node
// Pre-commit plain-text secret scanner (issue #606).
//
// The Husky pre-commit hook runs gitleaks when it is installed and always runs this scanner as
// well. It is a dependency-free fallback with the same high-confidence rules as .gitleaks.toml
// (YAML/env secret assignments, high-entropy values, PEM private keys) plus the Kubernetes
// plain-text `stringData` rule from scripts/check-secrets.sh, so a developer without gitleaks
// still cannot commit a plain-text secret. It scans only added lines of staged changes, redacts
// the matched secret from its output and exits 1 on any finding.

import { execFileSync } from "node:child_process";
import process from "node:process";
import { pathToFileURL } from "node:url";

export const ALLOWLIST = [
  /(?:^|\/)tests?\//,
  /(?:^|\/)__tests__\//,
  /(?:^|\/)e2e\//,
  /(?:^|\/)load-test\//,
  /\.example$/,
  /\.snap$/,
  /^docs\/benchmarks\//,
  /^docs\/openapi\//,
  /^docs\/knowledge-retrieval\.md$/,
  /^docs\/node-retries\.md$/,
];

const YAML_RULE = /^\s*(?:-\s*)?(?:secret|password|passwd|token|api[_-]?key|private[_-]?key)\s*:\s*["']?([A-Za-z0-9+/_][A-Za-z0-9+/_\-]{11,})/i;
const ENV_RULE = /^\s*(?:export\s+)?(?:[A-Z][A-Z0-9_]*)?(?:SECRET|PASSWORD|PASSWD|TOKEN|API_KEY|PRIVATE_KEY)\s*=\s*["']?([A-Za-z0-9+/_][A-Za-z0-9+/_\-]{11,})/;
const HIGH_ENTROPY_RULE = /^\s*(?:-\s*)?(?:(?:secret|password|passwd|token|api[_-]?key|private[_-]?key)\s*:\s*|(?:export\s+)?(?:[A-Z][A-Z0-9_]*)?(?:SECRET|PASSWORD|PASSWD|TOKEN|API_KEY|PRIVATE_KEY)\s*=\s*)["']?([A-Za-z0-9+/_][A-Za-z0-9+/_\-]{19,})/i;
const PEM_RULE = /-----BEGIN (?:RSA |EC |OPENSSH |DSA |PGP )?PRIVATE KEY-----/;
const QUOTED_SECRET_RULE = /(password|secret|token|api[._-]?key)\s*[:=]\s*["'][^"'$<>]{6,}["']/i;
const YAML_EXTENSIONS = /\.(?:ya?ml|properties|env)$/i;

export const RULES = [
  { id: "awap-pem-private-key", regex: PEM_RULE },
  { id: "awap-high-entropy-secret", regex: HIGH_ENTROPY_RULE, secretGroup: 1, minEntropy: 4.5 },
  { id: "awap-yaml-secret-assignment", regex: YAML_RULE, secretGroup: 1 },
  { id: "awap-env-secret-assignment", regex: ENV_RULE, secretGroup: 1 },
  {
    id: "awap-quoted-secret-literal",
    regex: QUOTED_SECRET_RULE,
    secretGroup: 1,
    extensions: YAML_EXTENSIONS,
  },
  {
    id: "awap-k8s-stringdata",
    regex: /^\s+stringData:/,
    paths: (file) => file.startsWith("infra/k8s/") && /\.ya?ml$/i.test(file),
  },
];

export function isAllowlisted(file) {
  const normalized = file.replaceAll("\\", "/");
  return ALLOWLIST.some((pattern) => pattern.test(normalized));
}

export function shannonEntropy(value) {
  const counts = new Map();
  for (const character of value) {
    counts.set(character, (counts.get(character) ?? 0) + 1);
  }
  let entropy = 0;
  for (const count of counts.values()) {
    const probability = count / value.length;
    entropy -= probability * Math.log2(probability);
  }
  return entropy;
}

/** Finds a secret in one added line and returns `{ ruleId, secret }` or null. */
export function matchLine(file, line) {
  for (const rule of RULES) {
    if (rule.paths && !rule.paths(file)) {
      continue;
    }
    if (rule.extensions && !rule.extensions.test(file)) {
      continue;
    }
    const match = line.match(rule.regex);
    if (!match) {
      continue;
    }
    const secret = rule.secretGroup === undefined ? match[0] : match[rule.secretGroup];
    if (rule.minEntropy !== undefined && shannonEntropy(secret) < rule.minEntropy) {
      continue;
    }
    return { ruleId: rule.id, secret };
  }
  return null;
}

/** Scans a single file's text; returns findings with 1-based line numbers. */
export function scanText(file, text) {
  if (isAllowlisted(file)) {
    return [];
  }
  const findings = [];
  const lines = text.split(/\r?\n/);
  lines.forEach((line, index) => {
    const match = matchLine(file, line);
    if (match) {
      findings.push({ file, line: index + 1, ruleId: match.ruleId, secret: match.secret, content: line });
    }
  });
  return findings;
}

/** Parses `git diff --cached --unified=0` output and scans only added lines. */
export function scanPatch(file, patch) {
  if (isAllowlisted(file)) {
    return [];
  }
  const findings = [];
  let lineNumber = 0;
  let inHunk = false;
  for (const line of patch.split(/\r?\n/)) {
    const hunk = line.match(/^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@/);
    if (hunk) {
      lineNumber = Number(hunk[1]);
      inHunk = true;
      continue;
    }
    if (!inHunk) {
      // File headers (`diff --git`, `---`, `+++`) precede the first hunk.
      continue;
    }
    if (line.startsWith("\\")) {
      continue;
    }
    if (line.startsWith("+")) {
      const content = line.slice(1);
      const match = matchLine(file, content);
      if (match) {
        findings.push({
          file,
          line: lineNumber,
          ruleId: match.ruleId,
          secret: match.secret,
          content,
        });
      }
      lineNumber += 1;
    } else if (line.startsWith(" ")) {
      // Context lines only appear if the patch is requested with context; keep the line in sync.
      lineNumber += 1;
    }
  }
  return findings;
}

export function redactLine(line, secret) {
  if (!secret) {
    return line;
  }
  return line.replaceAll(secret, "[REDACTED]");
}

/** Runs git in `cwd` and returns stdout as a string. */
export function git(cwd, args) {
  return execFileSync("git", ["-C", cwd, ...args], {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
  });
}

export function scanStaged(cwd) {
  const names = git(cwd, ["diff", "--cached", "--name-only", "-z", "--diff-filter=ACMR"]).split(
    "\0",
  );
  const findings = [];
  for (const file of names.filter(Boolean)) {
    if (isAllowlisted(file)) {
      continue;
    }
    const patch = git(cwd, ["diff", "--cached", "--unified=0", "--no-color", "--", file]);
    findings.push(...scanPatch(file, patch));
  }
  return findings;
}

export function formatFinding(finding) {
  return `${finding.file}:${finding.line} [${finding.ruleId}] ${redactLine(finding.content, finding.secret)}`;
}

export function main(argv = process.argv.slice(2)) {
  let cwd = process.cwd();
  for (let index = 0; index < argv.length; index += 1) {
    if (argv[index] === "--cwd") {
      cwd = argv[index + 1] ?? cwd;
      index += 1;
    } else if (argv[index] === "--staged") {
      continue;
    } else {
      console.error(`scan-staged-secrets: unknown argument: ${argv[index]}`);
      return 2;
    }
  }
  let findings;
  try {
    findings = scanStaged(cwd);
  } catch (error) {
    console.error(`scan-staged-secrets: FAIL cannot read staged changes: ${error.message}`);
    return 2;
  }
  if (findings.length === 0) {
    console.log("scan-staged-secrets: OK no plain-text secrets in staged changes");
    return 0;
  }
  console.error("scan-staged-secrets: FAIL plain-text secret detected in staged changes:");
  for (const finding of findings) {
    console.error(`  ${formatFinding(finding)}`);
  }
  console.error(
    "Remove the value, load it from Vault/External Secrets (docs/secret-rotation.md), then retry the commit.",
  );
  return 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
