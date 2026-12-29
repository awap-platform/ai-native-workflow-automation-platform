// Issue #657: the ZAP DAST scan must be a fail-closed merge gate with a versioned accepted
// findings baseline, unconditional report upload and teardown, bounded timeouts and branch
// protection registration. Every gate branch has a named test.
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

import { validateZapWorkflow, REQUIRED_JOB_NAME } from "../lib/zap-workflow.mjs";
import {
  evaluateZapGate,
  parseBaseline,
  parseZapReport,
  renderSummary,
  validateBaseline,
} from "../lib/zap-gate.mjs";

const WORKFLOW_PATH = ".github/workflows/zap-scan.yml";
const workflowText = () => readFileSync(WORKFLOW_PATH, "utf8");
const TARGET = "http://localhost:3000";

function report(alerts, site = TARGET) {
  return JSON.stringify({ "@programName": "ZAP", site: [{ "@name": site, alerts }] });
}

function alert(pluginid, riskcode, riskdesc, uri = `${TARGET}/login`, instances = true) {
  const entry = { pluginid: String(pluginid), alert: `Alert ${pluginid}`, riskcode: String(riskcode), riskdesc };
  if (instances) {
    entry.instances = [{ uri, method: "GET" }];
  }
  return entry;
}

function baseline(entries) {
  return JSON.stringify({ schema: 1, entries });
}

function evaluate(reportText, baselineText, now = "2026-12-29") {
  return evaluateZapGate({ reportText, baselineText, now });
}

function runCli(args) {
  return spawnSync(process.execPath, ["scripts/zap-gate.mjs", ...args], {
    encoding: "utf8",
  });
}

test("zapWorkflow.test.mjs asserts the scan step fails on alerts and uploads the report artifact", () => {
  const text = workflowText();
  assert.deepEqual(validateZapWorkflow(text), []);
  assert.match(text, /name: ZAP Scan/);
  assert.match(text, /zap-baseline\.py/);
  assert.match(text, /--network host/);
  assert.match(text, /node scripts\/zap-gate\.mjs/);
  assert.match(text, /--baseline \.github\/zap\/accepted-findings\.json/);
  assert.match(text, /--summary zap-report\/summary\.md/);
  assert.match(text, /--tested-urls-out zap-report\/tested-urls\.txt/);
  assert.match(text, /name: zap-report/);
  assert.match(text, /report\.json/);
  assert.match(text, /summary\.md/);
  assert.match(text, /tested-urls\.txt/);
  assert.match(text, /timeout-minutes: 30/);
  assert.match(text, /timeout-minutes: 15/);
  assert.match(text, /timeout-minutes: 8/);
  assert.match(text, /timeout-minutes: 5/);
  assert.match(text, /docker compose down -v --remove-orphans/);
});

test("a clean target run passes with zero high or medium alerts and writes the summary and tested URL list", () => {
  const dir = mkdtempSync(join(tmpdir(), "zap-gate-"));
  try {
    const reportFile = join(dir, "report.json");
    const baselineFile = join(dir, "baseline.json");
    const summaryFile = join(dir, "summary.md");
    const urlsFile = join(dir, "tested-urls.txt");
    writeFileSync(reportFile, report([]));
    writeFileSync(baselineFile, baseline([]));
    const result = runCli([
      "--report",
      reportFile,
      "--baseline",
      baselineFile,
      "--summary",
      summaryFile,
      "--tested-urls-out",
      urlsFile,
      "--now",
      "2026-12-29",
    ]);
    assert.equal(result.status, 0, result.stderr);
    const summary = readFileSync(summaryFile, "utf8");
    assert.match(summary, /Findings: High 0, Medium 0, Low 0, Informational 0/);
    assert.match(summary, /Gate result: PASS/);
    assert.match(summary, /### Tested URLs/);
    assert.match(summary, new RegExp(TARGET.replaceAll(".", "\\.")));
    assert.match(readFileSync(urlsFile, "utf8"), new RegExp(TARGET.replaceAll(".", "\\.")));
    assert.match(result.stdout, /zap-gate: PASS/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the report artifact contains the scan summary and tested URL list with instance URLs", () => {
  const result = evaluate(
    report([
      alert(10020, 1, "Low (1)", `${TARGET}/pricing`),
      { pluginid: "10021", alert: "No instances", riskcode: "0", riskdesc: "Informational (0)" },
    ]),
    baseline([]),
  );
  assert.equal(result.pass, true);
  assert.equal(result.counts.Low, 1);
  assert.equal(result.counts.Informational, 1);
  assert.ok(result.testedUrls.includes(`${TARGET}/pricing`));
  assert.ok(result.testedUrls.includes(TARGET));
  const summary = renderSummary(result);
  assert.match(summary, /Low 1, Informational 1/);
  assert.match(summary, /pricing/);
  assert.match(summary, /None\./);
});

test("a target with a new high alert fails the gate with the alert summary", () => {
  const result = evaluate(
    report([alert(10038, 3, "High (3)", `${TARGET}/admin`)]),
    baseline([]),
  );
  assert.equal(result.pass, false);
  assert.equal(result.counts.High, 1);
  assert.equal(result.blocking.length, 1);
  assert.equal(result.blocking[0].alert, "Alert 10038");
  const summary = renderSummary(result);
  assert.match(summary, /Gate result: FAIL/);
  assert.match(summary, /\| High \| 10038 \| Alert 10038 \| http:\/\/localhost:3000\/admin \| GET \|/);

  const dir = mkdtempSync(join(tmpdir(), "zap-high-"));
  try {
    const reportFile = join(dir, "report.json");
    const baselineFile = join(dir, "baseline.json");
    writeFileSync(reportFile, report([alert(10038, 3, "High (3)")]));
    writeFileSync(baselineFile, baseline([]));
    const cli = runCli(["--report", reportFile, "--baseline", baselineFile]);
    assert.equal(cli.status, 1);
    assert.match(cli.stdout, /::error title=ZAP High finding::Alert 10038/);
    assert.match(cli.stderr, /zap-gate: FAIL/);
    assert.match(cli.stderr, /\[High\] Alert 10038 \(10038\)/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("a new medium alert fails the gate while low and informational alerts pass", () => {
  const medium = evaluate(report([alert(10063, 2, "Medium (2)")]), baseline([]));
  assert.equal(medium.pass, false);
  assert.equal(medium.blocking[0].risk, "Medium");
  const lowOnly = evaluate(
    report([alert(10096, 1, "Low (1)"), alert(10097, 0, "Informational (0)")]),
    baseline([]),
  );
  assert.equal(lowOnly.pass, true);
  assert.equal(lowOnly.blocking.length, 0);
  // Risk parsed from riskdesc when riskcode is missing.
  const fallback = parseZapReport(
    JSON.stringify({ site: [{ "@name": TARGET, alerts: [{ pluginid: "1", alert: "A", riskdesc: "Medium (2)" }] }] }),
  );
  assert.equal(fallback.findings[0].risk, "Medium");
});

test("the baseline entry with a valid expiry is accepted and matches plugin and URL", () => {
  const accepted = evaluate(
    report([alert(10038, 3, "High (3)", `${TARGET}/admin`)]),
    baseline([
      {
        plugin_id: "10038",
        alert: "Alert 10038",
        url: `${TARGET}/admin`,
        owner: "platform-security",
        reason: "known compensating control",
        expires: "2027-06-30",
      },
    ]),
  );
  assert.equal(accepted.pass, true);
  assert.equal(accepted.accepted.length, 1);
  assert.equal(accepted.blocking.length, 0);
  const summary = renderSummary(accepted);
  assert.match(summary, /Accepted baseline matches: 1/);
  assert.match(summary, /platform-security/);
  assert.match(summary, /2027-06-30/);

  const wildcard = evaluate(
    report([alert(10038, 2, "Medium (2)", `${TARGET}/a`)]),
    baseline([
      { plugin_id: "10038", url: "*", owner: "security", reason: "accepted", expires: "2027-06-30" },
    ]),
  );
  assert.equal(wildcard.pass, true);
  const differentPlugin = evaluate(
    report([alert(10038, 2, "Medium (2)")]),
    baseline([
      { plugin_id: "99999", url: "*", owner: "security", reason: "accepted", expires: "2027-06-30" },
    ]),
  );
  assert.equal(differentPlugin.pass, false);
});

test("an expired baseline entry fails the gate", () => {
  const expired = evaluate(
    report([]),
    baseline([
      { plugin_id: "10038", url: "*", owner: "security", reason: "accepted", expires: "2026-12-28" },
    ]),
  );
  assert.equal(expired.pass, false);
  assert.match(expired.baselineViolations.join("\n"), /expired on 2026-12-28/);

  const dir = mkdtempSync(join(tmpdir(), "zap-expired-"));
  try {
    const reportFile = join(dir, "report.json");
    const baselineFile = join(dir, "baseline.json");
    writeFileSync(reportFile, report([]));
    writeFileSync(
      baselineFile,
      baseline([
        { plugin_id: "10038", url: "*", owner: "security", reason: "accepted", expires: "2026-12-28" },
      ]),
    );
    const cli = runCli(["--report", reportFile, "--baseline", baselineFile, "--now", "2026-12-29"]);
    assert.equal(cli.status, 1);
    assert.match(cli.stdout, /::error title=ZAP baseline violation::/);
    assert.match(cli.stderr, /1 baseline violation/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("malformed or incomplete baseline entries fail the gate and malformed baseline input is undecidable", () => {
  const missing = validateBaseline(
    { entries: [{ plugin_id: "1", expires: "2027-01-01" }] },
    "2026-12-29",
  );
  assert.match(missing.violations.join("\n"), /has no owner/);
  assert.match(missing.violations.join("\n"), /has no reason/);
  const invalid = validateBaseline(
    { entries: [{ plugin_id: "", owner: "x", reason: "y", expires: "tomorrow" }, "not-an-object"] },
    "2026-12-29",
  );
  assert.match(invalid.violations.join("\n"), /has no plugin_id/);
  assert.match(invalid.violations.join("\n"), /has no valid expiry date/);
  assert.match(invalid.violations.join("\n"), /is not an object/);
  const malformedDate = evaluate(
    report([]),
    baseline([{ plugin_id: "1", owner: "x", reason: "y", expires: "2026-02-30" }]),
  );
  assert.equal(malformedDate.pass, false);

  assert.throws(() => parseBaseline("{ not json"), /not valid JSON/);
  assert.throws(() => parseBaseline("[]"), /must be a JSON object/);
  assert.throws(() => parseBaseline('{"schema":1}'), /no entries array/);
});

test("zapWorkflow.test.mjs fails when report-only settings or allow_issue_writing remain without a failing path", () => {
  const reportOnly = workflowText().replace(
    "      - name: Evaluate ZAP findings gate",
    "      - name: Old report only\n        uses: zaproxy/action-baseline@v0.15.0\n        with:\n          fail_action: false\n          allow_issue_writing: false\n      - name: Evaluate ZAP findings gate",
  );
  assert.match(validateZapWorkflow(reportOnly).join("\n"), /report-only settings/);
  const allowIssue = workflowText().replace(
    "      - name: Evaluate ZAP findings gate",
    "      - name: Old issue writing\n        with:\n          allow_issue_writing: false\n      - name: Evaluate ZAP findings gate",
  );
  assert.match(validateZapWorkflow(allowIssue).join("\n"), /allow_issue_writing/);
  const disabled = workflowText().replace(
    "      - name: Upload ZAP report",
    "      - name: Continue on error\n        continue-on-error: true\n      - name: Upload ZAP report",
  );
  assert.match(validateZapWorkflow(disabled).join("\n"), /continue-on-error/);
});

test("zapWorkflow.test.mjs fails when the report upload is conditioned on success only", () => {
  const conditional = workflowText().replace(
    "      - name: Upload ZAP report\n        if: always()",
    "      - name: Upload ZAP report\n        if: success()",
  );
  assert.match(validateZapWorkflow(conditional).join("\n"), /upload must be unconditional/);
  const removed = workflowText().replace(/      - name: Upload ZAP report[\s\S]*?(?=      - name: Tear down)/, "");
  assert.match(validateZapWorkflow(removed).join("\n"), /report upload step is missing/);
  const missingPath = workflowText().replace("            zap-report/tested-urls.txt\n", "");
  assert.match(validateZapWorkflow(missingPath).join("\n"), /must include tested-urls\.txt/);
  const badAction = workflowText().replace("actions/upload-artifact@v7", "actions/cache@v4");
  assert.match(validateZapWorkflow(badAction).join("\n"), /actions\/upload-artifact@v7/);
  const badName = workflowText().replace("          name: zap-report", "          name: reports");
  assert.match(validateZapWorkflow(badName).join("\n"), /artifact name must be zap-report/);
});

test("teardown runs and kills the stack even when the scan fails or times out", () => {
  const conditional = workflowText().replace(
    "      - name: Tear down the Docker Compose stack\n        if: always()",
    "      - name: Tear down the Docker Compose stack\n        if: success()",
  );
  assert.match(validateZapWorkflow(conditional).join("\n"), /teardown step must run unconditionally/);
  const removed = workflowText().replace(/      - name: Tear down the Docker Compose stack[\s\S]*$/, "");
  assert.match(validateZapWorkflow(removed).join("\n"), /teardown step is missing/);
  const noDown = workflowText().replace("docker compose down -v --remove-orphans", "echo cleanup");
  assert.match(validateZapWorkflow(noDown).join("\n"), /docker compose down/);
  const notLast = workflowText().replace(
    "      - name: Upload ZAP report",
    "      - name: Late tear down stack\n        if: always()\n        timeout-minutes: 5\n        run: docker compose down\n        working-directory: infra\n      - name: Upload ZAP report",
  );
  assert.match(validateZapWorkflow(notLast).join("\n"), /teardown step must be the last step/);
  const noTimeout = workflowText().replace("        timeout-minutes: 5\n        run: docker compose down", "        run: docker compose down");
  assert.match(validateZapWorkflow(noTimeout).join("\n"), /teardown step must set a bounded timeout/);
});

test("zapWorkflow.test.mjs fails when the fail-closed gate or its inputs are removed", () => {
  const missingGate = workflowText().replace(
    /      - name: Evaluate ZAP findings gate[\s\S]*?(?=      - name: Upload ZAP report)/,
    "",
  );
  assert.match(validateZapWorkflow(missingGate).join("\n"), /fail-closed ZAP gate step is missing/);
  const conditionalGate = workflowText().replace(
    "      - name: Evaluate ZAP findings gate\n        if: always()",
    "      - name: Evaluate ZAP findings gate\n        if: success()",
  );
  assert.match(validateZapWorkflow(conditionalGate).join("\n"), /gate step must run unconditionally/);
  const noScript = workflowText().replace("node scripts/zap-gate.mjs", "echo gate");
  assert.match(validateZapWorkflow(noScript).join("\n"), /must invoke scripts\/zap-gate\.mjs/);
  const noBaseline = workflowText().replace("            --baseline .github/zap/accepted-findings.json \\\n", "");
  assert.match(validateZapWorkflow(noBaseline).join("\n"), /must pass --report and --baseline/);
  const uploadBeforeGate = workflowText().replace(
    /      - name: Upload ZAP report[\s\S]*?(?=      - name: Tear down)/,
    "",
  ).replace(
    "      - name: Evaluate ZAP findings gate",
    "      - name: Upload ZAP report\n        if: always()\n        uses: actions/upload-artifact@v7\n        with:\n          name: zap-report\n          path: |\n            zap-report/report.json\n            zap-report/summary.md\n            zap-report/tested-urls.txt\n      - name: Evaluate ZAP findings gate",
  );
  assert.match(validateZapWorkflow(uploadBeforeGate).join("\n"), /upload must follow the gate step/);
});

test("zapWorkflow.test.mjs fails when the scan command, timeouts, triggers or job name are mutated", () => {
  const wrongJob = workflowText().replace("    name: ZAP Scan", "    name: Baseline Scan");
  assert.match(validateZapWorkflow(wrongJob).join("\n"), /job name must be ZAP Scan/);
  const noJobTimeout = workflowText().replace("    timeout-minutes: 30\n", "");
  assert.match(validateZapWorkflow(noJobTimeout).join("\n"), /job must set a bounded timeout/);
  const noScanTimeout = workflowText().replace("      - name: Run ZAP scan\n        timeout-minutes: 15", "      - name: Run ZAP scan");
  assert.match(validateZapWorkflow(noScanTimeout).join("\n"), /scan step must set a bounded timeout/);
  const noPull = workflowText().replace("  pull_request:\n", "");
  assert.match(validateZapWorkflow(noPull).join("\n"), /must run on pull_request/);
  const noMain = workflowText().replace("    branches: [main]", "    branches: [develop]");
  assert.match(validateZapWorkflow(noMain).join("\n"), /must run on push to main/);
  const noSchedule = workflowText().replace(/  schedule:\n    - cron: "0 4 \* \* 0"\n/, "");
  assert.match(validateZapWorkflow(noSchedule).join("\n"), /must keep a scheduled run/);
  const noPermissions = workflowText().replace("permissions:\n  contents: read\n", "");
  assert.match(validateZapWorkflow(noPermissions).join("\n"), /contents: read permissions/);
  const wrongCommand = workflowText().replace("zap-baseline.py", "curl");
  assert.match(validateZapWorkflow(wrongCommand).join("\n"), /zap-baseline\.py or zap-full-scan\.py/);
  const noNetwork = workflowText().replace("--network host", "--network none");
  assert.match(validateZapWorkflow(noNetwork).join("\n"), /must target the stack on the host network/);
  const noScan = workflowText().replace(/      - name: Run ZAP scan[\s\S]*?(?=      - name: Evaluate)/, "");
  assert.match(validateZapWorkflow(noScan).join("\n"), /ZAP scan step is missing/);
  const noZapJob = workflowText().replace(/jobs:\n  zap:[\s\S]*$/, "jobs: {}\n");
  assert.match(validateZapWorkflow(noZapJob).join("\n"), /the zap job is missing/);
  assert.match(validateZapWorkflow("jobs: [").join("\n"), /not valid YAML/);
  assert.match(validateZapWorkflow("- just a list").join("\n"), /not a YAML mapping/);
  const noSteps = workflowText().replace(/    steps:\n[\s\S]*$/, "    steps: {}\n");
  assert.match(validateZapWorkflow(noSteps).join("\n"), /has no steps/);
});

test("Branch-protection script lists the ZAP Scan job and fails when the job is not listed", () => {
  const expected = spawnSync("bash", ["scripts/apply-branch-protection.sh", "--expected"], {
    encoding: "utf8",
  });
  assert.equal(expected.status, 0, expected.stderr);
  const contexts = JSON.parse(expected.stdout).required_status_checks.contexts;
  assert.ok(contexts.includes(REQUIRED_JOB_NAME), `expected ${REQUIRED_JOB_NAME} in ${contexts}`);

  const dir = mkdtempSync(join(tmpdir(), "zap-branch-"));
  try {
    const workflows = join(dir, "workflows");
    cpSync(".github/workflows", workflows, { recursive: true });
    const zap = join(workflows, "zap-scan.yml");
    writeFileSync(zap, readFileSync(zap, "utf8").replace("    name: ZAP Scan", "    name: Baseline Scan"));
    const result = spawnSync(
      "bash",
      ["scripts/apply-branch-protection.sh", "--dry-run", "--repo", "owner/repo", "--workflows-dir", workflows],
      { encoding: "utf8" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /required check 'ZAP Scan' does not match/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("zap-gate CLI fails closed on missing, empty, malformed and wrong-schema inputs", () => {
  const dir = mkdtempSync(join(tmpdir(), "zap-negative-"));
  try {
    const reportFile = join(dir, "report.json");
    const baselineFile = join(dir, "baseline.json");
    const write = (name, value) => {
      const file = join(dir, name);
      writeFileSync(file, value);
      return file;
    };
    const empty = write("empty.json", "");
    const malformed = write("malformed.json", "{ [");
    const list = write("list.json", "[]");
    const noSite = write("no-site.json", '{"alerts":[]}');
    const emptySite = write("empty-site.json", '{"site":[]}');
    const noName = write("no-name.json", '{"site":[{"alerts":[]}]}');
    const badSite = write("bad-site.json", '{"site":["x"]}');
    const badAlerts = write("bad-alerts.json", '{"site":[{"@name":"http://x","alerts":{}}]}');
    const badAlert = write("bad-alert.json", '{"site":[{"@name":"http://x","alerts":["x"]}]}');
    const noPlugin = write("no-plugin.json", '{"site":[{"@name":"http://x","alerts":[{"riskcode":"0"}]}]}');
    const unknownRisk = write("unknown-risk.json", '{"site":[{"@name":"http://x","alerts":[{"pluginid":"1","riskdesc":"Weird"}]}]}');
    const goodReport = write("good.json", report([]));
    const goodBaseline = write("good-baseline.json", baseline([]));
    const badBaseline = write("bad-baseline.json", "{ [");
    const listBaseline = write("list-baseline.json", "[]");
    const noEntries = write("no-entries.json", '{"schema":1}');

    for (const file of [
      empty,
      malformed,
      list,
      noSite,
      emptySite,
      noName,
      badSite,
      badAlerts,
      badAlert,
      noPlugin,
      unknownRisk,
    ]) {
      const result = runCli(["--report", file, "--baseline", goodBaseline]);
      assert.equal(result.status, 2, `${file}: ${result.stderr}`);
    }
    for (const file of [empty, malformed, listBaseline, noEntries]) {
      const result = runCli(["--report", goodReport, "--baseline", file]);
      assert.equal(result.status, 2, `${file}: ${result.stderr}`);
    }
    assert.equal(runCli(["--report", join(dir, "missing.json"), "--baseline", goodBaseline]).status, 2);
    assert.equal(runCli(["--report", goodReport, "--baseline", join(dir, "missing.json")]).status, 2);
    assert.equal(runCli(["--baseline", goodBaseline]).status, 2);
    assert.equal(runCli(["--report", goodReport, "--unknown"]).status, 2);
    assert.equal(runCli(["--report"]).status, 2);
    assert.equal(runCli(["--report", goodReport, "--baseline", goodBaseline, "--now", "29-12-2026"]).status, 2);
    assert.equal(runCli(["--report", goodReport, "--baseline", badBaseline]).status, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("the committed accepted-findings baseline is valid and the workflow rules file stays deterministic", () => {
  const text = readFileSync(".github/zap/accepted-findings.json", "utf8");
  const document = parseBaseline(text);
  assert.ok(Array.isArray(document.entries));
  assert.deepEqual(validateBaseline(document, "2026-12-29").violations, []);
  const rules = readFileSync(".github/zap/rules.tsv", "utf8");
  assert.match(rules, /^10096\tIGNORE\t/m);
});
