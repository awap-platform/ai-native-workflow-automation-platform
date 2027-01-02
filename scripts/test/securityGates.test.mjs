// Issue #742: every security scan stays a blocking gate that fails on a synthetic finding, and
// the branch-protection policy keeps requiring each security context.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import { evaluateZapGate } from "../lib/zap-gate.mjs";
import { validateBaseline } from "../lib/zap-gate.mjs";

const read = (relative) => readFileSync(join(process.cwd(), relative), "utf8");
const SECURITY_CONTEXTS = [
  "CodeQL",
  "Code Quality",
  "Vulnerability Scan",
  "Secret Scan",
  "Dependency Scan",
  "ZAP Scan",
];

function zapReport(riskcode, riskdesc) {
  return JSON.stringify({
    "@programName": "ZAP",
    site: [
      {
        "@name": "http://localhost:3000",
        alerts: [
          {
            pluginid: "40012",
            alert: "Cross Site Scripting",
            riskcode: String(riskcode),
            riskdesc,
            instances: [{ uri: "http://localhost:3000/search", method: "GET" }],
          },
        ],
      },
    ],
  });
}

test("every security scan context is required by the committed branch-protection policy", () => {
  const policy = JSON.parse(read("settings/branch-protection.json"));
  const contexts = policy.required_status_checks.contexts;
  const script = read("scripts/apply-branch-protection.sh");
  for (const context of SECURITY_CONTEXTS) {
    assert.ok(contexts.includes(context), `missing required context ${context}`);
    assert.ok(script.includes(`"${context}"`), `apply script does not list ${context}`);
  }
});

test("Trivy fails on a synthetic HIGH finding and names the CVE", () => {
  const dir = mkdtempSync(join(tmpdir(), "security-gates-"));
  try {
    const report = join(dir, "trivy.json");
    writeFileSync(
      report,
      JSON.stringify({
        Results: [
          {
            Target: "app.jar",
            Vulnerabilities: [
              { VulnerabilityID: "CVE-2027-1234", Severity: "HIGH", PkgName: "demo-lib" },
            ],
          },
        ],
      }),
    );
    const result = spawnSync(
      process.execPath,
      [
        "scripts/trivy-regression-report.mjs",
        "--input",
        report,
        "--fail-on",
        "CRITICAL,HIGH",
        "--json-out",
        join(dir, "out.json"),
      ],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stdout, /CVE-2027-1234/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the ZAP gate fails on a synthetic High and Medium finding and accepts a clean report", () => {
  const baseline = JSON.stringify({ schema: 1, entries: [] });
  const high = evaluateZapGate({
    reportText: zapReport(3, "High (3)"),
    baselineText: baseline,
    now: "2027-01-02",
  });
  assert.equal(high.pass, false);
  const medium = evaluateZapGate({
    reportText: zapReport(2, "Medium (2)"),
    baselineText: baseline,
    now: "2027-01-02",
  });
  assert.equal(medium.pass, false);
  const clean = evaluateZapGate({
    reportText: zapReport(0, "Informational (0)"),
    baselineText: baseline,
    now: "2027-01-02",
  });
  assert.equal(clean.pass, true);
});

test("a tampered accepted-findings baseline fails validation", () => {
  const tampered = JSON.stringify({
    schema: 1,
    entries: [{ pluginid: "40012", url: "http://localhost:3000/search", owner: "", expires: "2020-01-01" }],
  });
  const document = JSON.parse(tampered);
  const violations = validateBaseline(document, "2027-01-02").violations;
  assert.ok(violations.length > 0, "a tampered entry must not pass validation");
});

test("the ZAP rules file exists and the workflow mounts and passes it", () => {
  const rules = read(".github/zap/rules.tsv");
  assert.match(rules, /^10096\tIGNORE\t/m);
  const workflow = read(".github/workflows/zap-scan.yml");
  assert.ok(workflow.includes('-v "$PWD/.github/zap:/zap/rules:ro"'));
  assert.ok(workflow.includes("-c /zap/rules/rules.tsv"));
});

test("a missing NVD API key fails the Dependency Scan job closed", () => {
  const ci = read(".github/workflows/ci.yml");
  assert.match(ci, /NVD_API_KEY:\s*\$\{\{\s*secrets\.NVD_API_KEY\s*\}\}/);
  assert.match(ci, /if \[ -z "\$NVD_API_KEY" \]; then\s*\n\s*echo "[^"]*required[^"]*"\s*\n\s*exit 1/);
});

test("the staged secret scanner fails on a synthetic staged secret", () => {
  const dir = mkdtempSync(join(tmpdir(), "security-gates-secret-"));
  try {
    spawnSync("git", ["init", "-q"], { cwd: dir });
    writeFileSync(
      join(dir, "application-prod.yml"),
      'spring:\n  security:\n    jwt:\n      secret: "s3cr3tValueThatMustFailScanning123"\n',
    );
    spawnSync("git", ["add", "application-prod.yml"], { cwd: dir });
    const scanner = join(process.cwd(), "scripts/scan-staged-secrets.mjs");
    const result = spawnSync(process.execPath, [scanner, "--staged"], {
      cwd: dir,
      encoding: "utf8",
    });
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr + result.stdout, /application-prod\.yml/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("no security workflow step lets a scan continue on error", async () => {
  const { scanWorkflows } = await import("../ci/check-workflow-safety.mjs");
  assert.deepEqual(scanWorkflows(), []);
});
