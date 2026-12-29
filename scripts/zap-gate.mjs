#!/usr/bin/env node
// Fail-closed ZAP DAST gate CLI (issue 657).
//
// Parses the ZAP JSON report, applies the versioned accepted-findings baseline with owner and
// expiry metadata, writes the Markdown summary and tested URL list, emits annotations and exits
// 1 on any new High/Medium finding or baseline violation, 2 when input cannot be evaluated.

import process from "node:process";
import { writeFileSync } from "node:fs";
import { pathToFileURL } from "node:url";

import { GateInputError, readInput, reportUndecidable } from "./lib/gate-exit.mjs";
import { evaluateZapGate, renderSummary } from "./lib/zap-gate.mjs";

function parseArgs(argv) {
  const args = {
    report: null,
    baseline: ".github/zap/accepted-findings.json",
    summary: null,
    testedUrlsOut: null,
    now: new Date().toISOString().slice(0, 10),
  };
  for (let index = 0; index < argv.length; index += 1) {
    const flag = argv[index];
    if (!["--report", "--baseline", "--summary", "--tested-urls-out", "--now"].includes(flag)) {
      throw new GateInputError(`zap-gate: unknown option ${flag}`);
    }
    const value = argv[index + 1];
    if (value === undefined) {
      throw new GateInputError(`zap-gate: missing value for ${flag}`);
    }
    if (flag === "--report") args.report = value;
    if (flag === "--baseline") args.baseline = value;
    if (flag === "--summary") args.summary = value;
    if (flag === "--tested-urls-out") args.testedUrlsOut = value;
    if (flag === "--now") args.now = value;
    index += 1;
  }
  if (!args.report) {
    throw new GateInputError("zap-gate: --report is required");
  }
  return args;
}

export function main(argv = process.argv.slice(2)) {
  try {
    const args = parseArgs(argv);
    const reportText = readInput(args.report, "zap-gate");
    const baselineText = readInput(args.baseline, "zap-gate");
    const result = evaluateZapGate({ reportText, baselineText, now: args.now });
    const summary = renderSummary(result);
    if (args.summary) {
      writeFileSync(args.summary, summary, "utf8");
    }
    if (args.testedUrlsOut) {
      writeFileSync(args.testedUrlsOut, `${result.testedUrls.join("\n")}\n`, "utf8");
    }
    for (const finding of result.blocking) {
      console.log(
        `::error title=ZAP ${finding.risk} finding::${finding.alert} at ${finding.url} (plugin ${finding.pluginId})`,
      );
    }
    for (const violation of result.baselineViolations) {
      console.log(`::error title=ZAP baseline violation::${violation}`);
    }
    if (!result.pass) {
      console.error(
        `zap-gate: FAIL - ${result.blocking.length} new High/Medium finding(s), ${result.baselineViolations.length} baseline violation(s)`,
      );
      for (const finding of result.blocking) {
        console.error(`  - [${finding.risk}] ${finding.alert} (${finding.pluginId}) at ${finding.url}`);
      }
      return 1;
    }
    console.log(
      `zap-gate: PASS - High ${result.counts.High}, Medium ${result.counts.Medium}, Low ${result.counts.Low}, Informational ${result.counts.Informational}; accepted ${result.accepted.length}`,
    );
    return 0;
  } catch (error) {
    return reportUndecidable("zap-gate", error);
  }
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = main();
}
