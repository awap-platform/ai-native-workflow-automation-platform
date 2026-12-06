#!/usr/bin/env node
// Refuses a security gate that is allowed to fail (issue #426).
//
// `continue-on-error: true` on a scanner turns "the scan did not run" into a green build. This
// walks the workflow text: for every such flag it looks at the step it belongs to and at the job
// that contains the step, and fails when either one is a security gate.

import { readFileSync, readdirSync } from "node:fs";
import { pathToFileURL } from "node:url";

/** Words that identify a security gate by job name, step name or command. */
export const SECURITY_MARKERS = [
  "trivy",
  "gitleaks",
  "owasp",
  "codeql",
  "zap",
  "sbom",
  "sonar",
  "secret",
  "vulnerability",
  "dependency",
  "cosign",
  "security",
];

const FLAG = /continue-on-error:\s*true/i;
const JOB_HEADER = /^  ([A-Za-z0-9_-]+):\s*$/;
const STEP_HEADER = /^\s*- name:\s*(.+)$/;

/** True when a piece of text describes a security gate. */
export function isSecurityText(text) {
  const lower = String(text ?? "").toLowerCase();
  return SECURITY_MARKERS.some((marker) => lower.includes(marker));
}

/** Index of the job header that contains {@code index}, or -1. */
export function jobStart(lines, index) {
  for (let i = index; i >= 0; i -= 1) {
    if (JOB_HEADER.test(lines[i])) {
      return i;
    }
  }
  return -1;
}

/** Start index of the step that contains {@code index} (its `- name:` line), or the job start. */
export function stepStart(lines, index) {
  for (let i = index; i >= 0; i -= 1) {
    if (STEP_HEADER.test(lines[i])) {
      return i;
    }
    if (JOB_HEADER.test(lines[i])) {
      return i;
    }
  }
  return 0;
}

/**
 * Every `continue-on-error: true` that protects a security gate.
 *
 * @returns {string[]} human-readable violations
 */
export function findDisabledGates(text, source = "workflow") {
  const lines = String(text ?? "").split(/\r?\n/);
  const violations = [];
  for (let index = 0; index < lines.length; index += 1) {
    if (!FLAG.test(lines[index])) {
      continue;
    }
    const job = jobStart(lines, index);
    const step = stepStart(lines, index);
    const jobText = job >= 0 ? lines[job] : "";
    // The command usually follows the flag, so the step block reaches a few lines past it.
    const stepText = lines.slice(step, Math.min(lines.length, index + 6)).join("\n");
    // A step-level flag only matters when the step itself is a security gate; an operational step
    // inside a security job (opening the tracking issue, for example) may still be best-effort.
    const stepName = (lines[step] ?? "").toLowerCase();
    // Operational follow-ups (opening or closing the tracking issue) are not scans.
    const operational = /(issue|comment|notify|announce|label)/.test(stepName);
    const hasStepHeader = STEP_HEADER.test(lines[step] ?? "");
    let flagged;
    if (hasStepHeader) {
      flagged = !operational && isSecurityText(stepText);
    } else {
      flagged = isSecurityText(jobText);
    }
    if (flagged) {
      const label = (lines[step] ?? "").trim() || jobText.trim() || "unnamed block";
      violations.push(`${source}: ${label} is allowed to fail (continue-on-error: true)`);
    }
  }
  return [...new Set(violations)];
}

/** Scans every workflow in {@code directory}. */
export function scanWorkflows(directory = ".github/workflows", fs = { readFileSync, readdirSync }) {
  const violations = [];
  for (const name of fs.readdirSync(directory).filter((file) => file.endsWith(".yml"))) {
    violations.push(...findDisabledGates(fs.readFileSync(`${directory}/${name}`, "utf8"), name));
  }
  return violations;
}

function main() {
  const violations = scanWorkflows();
  if (violations.length > 0) {
    console.error("Security gates must not be allowed to fail:");
    for (const violation of violations) {
      console.error(`  - ${violation}`);
    }
    process.exitCode = 1;
    return;
  }
  console.log("No security step is allowed to fail.");
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main();
}
