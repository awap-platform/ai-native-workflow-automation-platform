// Workflow policy for the ZAP DAST merge gate (issue 657).
//
// Fails when the workflow stays report-only, keeps allow_issue_writing, lacks the fail-closed
// gate, conditions the report upload on success, drops the unconditional teardown, loses the
// bounded timeouts or removes the required job name.

import { parse } from "yaml";

const REQUIRED_JOB_NAME = "ZAP Scan";
const REPORT_ONLY = /\bfail_action\s*:\s*false|\ballow_issue_writing\s*:/i;

/** Validates the ZAP workflow text; returns a list of human-readable violations. */
export function validateZapWorkflow(text) {
  const violations = [];
  let doc;
  try {
    doc = parse(text);
  } catch (error) {
    return [`zap-scan.yml is not valid YAML (${error.message})`];
  }
  if (!doc || typeof doc !== "object" || Array.isArray(doc)) {
    return ["zap-scan.yml is not a YAML mapping"];
  }
  if (REPORT_ONLY.test(text)) {
    violations.push("report-only settings (allow_issue_writing or fail_action) must not remain");
  }
  if (/continue-on-error\s*:\s*true/i.test(text)) {
    violations.push("ZAP gate must not allow failure (continue-on-error: true)");
  }
  const jobs = doc.jobs ?? {};
  const job = jobs.zap;
  if (!job) {
    violations.push("the zap job is missing");
    return violations;
  }
  if (job.name !== REQUIRED_JOB_NAME) {
    violations.push(`job name must be ${REQUIRED_JOB_NAME} for branch protection (got ${job.name})`);
  }
  const jobTimeout = Number(job["timeout-minutes"]);
  if (!Number.isFinite(jobTimeout) || jobTimeout <= 0 || jobTimeout > 60) {
    violations.push("the zap job must set a bounded timeout-minutes (1..60)");
  }
  const triggers = doc.on ?? doc[true] ?? {};
  if (!Object.prototype.hasOwnProperty.call(triggers, "pull_request")) {
    violations.push("the workflow must run on pull_request");
  }
  if (!triggers.push || !Array.isArray(triggers.push.branches) || !triggers.push.branches.includes("main")) {
    violations.push("the workflow must run on push to main");
  }
  if (!Array.isArray(triggers.schedule) || triggers.schedule.length === 0) {
    violations.push("the workflow must keep a scheduled run");
  }
  const permissions = job.permissions ?? doc.permissions ?? {};
  if (permissions.contents !== "read") {
    violations.push("the workflow must declare contents: read permissions");
  }
  if (!Array.isArray(job.steps)) {
    violations.push("the zap job has no steps");
    return violations;
  }
  const steps = job.steps;
  const nameOf = (step) => String(step.name ?? "");
  const scanIndex = steps.findIndex((step) => /run zap/i.test(nameOf(step)));
  if (scanIndex === -1) {
    violations.push("the ZAP scan step is missing");
  } else {
    const scan = steps[scanIndex];
    const run = String(scan.run ?? "");
    if (!/(zap-baseline\.py|zap-full-scan\.py)/.test(run)) {
      violations.push("the ZAP scan step must run zap-baseline.py or zap-full-scan.py");
    }
    if (!/--network host/.test(run)) {
      violations.push("the ZAP scan step must target the stack on the host network");
    }
    const timeout = Number(scan["timeout-minutes"]);
    if (!Number.isFinite(timeout) || timeout <= 0 || timeout > 30) {
      violations.push("the ZAP scan step must set a bounded timeout-minutes (1..30)");
    }
  }
  const gateIndex = steps.findIndex((step) => /evaluate zap/i.test(nameOf(step)));
  if (gateIndex === -1) {
    violations.push("the fail-closed ZAP gate step is missing");
  } else {
    const gate = steps[gateIndex];
    const run = String(gate.run ?? "");
    if (!run.includes("scripts/zap-gate.mjs")) {
      violations.push("the gate step must invoke scripts/zap-gate.mjs");
    }
    if (!run.includes("--report") || !run.includes("--baseline")) {
      violations.push("the gate step must pass --report and --baseline");
    }
    if (gate.if !== "always()") {
      violations.push("the gate step must run unconditionally (if: always())");
    }
  }
  const upload = steps.find((step) => /upload zap report/i.test(nameOf(step)));
  if (!upload) {
    violations.push("the ZAP report upload step is missing");
  } else {
    if (upload.uses !== "actions/upload-artifact@v7") {
      violations.push("the report upload must use actions/upload-artifact@v7");
    }
    if (upload.if !== "always()") {
      violations.push("the report upload must be unconditional (if: always()), not success-only");
    }
    const path = String(upload.with?.path ?? "");
    for (const required of ["report.json", "summary.md", "tested-urls.txt"]) {
      if (!path.includes(required)) {
        violations.push(`the report upload must include ${required}`);
      }
    }
    if (!String(upload.with?.name ?? "").includes("zap-report")) {
      violations.push("the report upload artifact name must be zap-report");
    }
  }
  const teardown = steps.find((step) => /tear down/i.test(nameOf(step)));
  if (!teardown) {
    violations.push("the unconditional teardown step is missing");
  } else {
    if (teardown.if !== "always()") {
      violations.push("the teardown step must run unconditionally (if: always())");
    }
    if (!String(teardown.run ?? "").includes("docker compose down")) {
      violations.push("the teardown step must run docker compose down even after failures");
    }
    if (steps[steps.length - 1] !== teardown) {
      violations.push("the teardown step must be the last step");
    }
    const timeout = Number(teardown["timeout-minutes"]);
    if (!Number.isFinite(timeout) || timeout <= 0 || timeout > 10) {
      violations.push("the teardown step must set a bounded timeout-minutes (1..10)");
    }
  }
  if (scanIndex !== -1 && gateIndex !== -1 && gateIndex < scanIndex) {
    violations.push("the ZAP scan step must precede the gate step");
  }
  if (upload && gateIndex !== -1 && steps.indexOf(upload) < gateIndex) {
    violations.push("the report upload must follow the gate step so the summary is included");
  }
  return violations;
}

export { REQUIRED_JOB_NAME };
