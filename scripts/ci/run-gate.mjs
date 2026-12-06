#!/usr/bin/env node
// Runs one gate script and turns "could not evaluate" into a red build (issue #426).
//
// Contract shared by every gate: exit 0 = pass, 1 = the gate found a problem, 2 = the gate could not
// decide (missing report, crashed scanner, unparsable input). A crash must never look like a pass,
// and a transient 2 is retried once so a flaky download does not block a merge.

import { spawnSync } from "node:child_process";
import { pathToFileURL } from "node:url";

/** Exit codes as the CI contract defines them. */
export const EXIT = { PASS: 0, FAIL: 1, UNDECIDABLE: 2 };

/**
 * Maps a child exit status to the wrapper exit code.
 *
 * <p>A signal (killed) or an unexpected status is undecidable, not a pass: the wrapper exists to
 * make sure "we do not know" fails the build.
 */
export function classify(status) {
  if (status === EXIT.PASS) {
    return EXIT.PASS;
  }
  if (status === EXIT.FAIL) {
    return EXIT.FAIL;
  }
  return EXIT.UNDECIDABLE;
}

/**
 * Runs {@code command} once, retrying a single time when the gate reported 2 and retries are on.
 *
 * @param {(command: string[]) => number} run injectable runner; returns an exit status
 * @param {string[]} command the command to run
 * @param {{retries?: number}} options
 */
export function runGate(run, command, options = {}) {
  const retries = Math.max(0, options.retries ?? 0);
  let attempt = 0;
  let status = EXIT.UNDECIDABLE;
  while (attempt <= retries) {
    status = classify(run(command));
    if (status !== EXIT.UNDECIDABLE) {
      return { status, attempts: attempt + 1 };
    }
    attempt += 1;
  }
  return { status, attempts: attempt };
}

/** A reviewer-facing explanation for a non-zero status. */
export function explain(status, command) {
  const rendered = command.join(" ");
  if (status === EXIT.FAIL) {
    return `Gate failed: ${rendered}`;
  }
  if (status === EXIT.UNDECIDABLE) {
    return `Gate could not evaluate its input (exit 2): ${rendered}. This is a failure, not a skip.`;
  }
  return `Gate passed: ${rendered}`;
}

function main(argv) {
  const separator = argv.indexOf("--");
  if (separator < 0 || separator === argv.length - 1) {
    console.error("Usage: node scripts/ci/run-gate.mjs [--retries N] -- <command> [args...]");
    process.exitCode = EXIT.UNDECIDABLE;
    return;
  }
  const optionArgs = argv.slice(0, separator);
  const retriesIndex = optionArgs.indexOf("--retries");
  const retries = retriesIndex >= 0 ? Number(optionArgs[retriesIndex + 1] ?? 0) : 0;
  const command = argv.slice(separator + 1);

  const result = runGate(
    (cmd) => {
      const [program, ...rest] = cmd;
      const child = spawnSync(program, rest, { stdio: "inherit" });
      return child.status === null ? EXIT.UNDECIDABLE : child.status;
    },
    command,
    { retries: Number.isFinite(retries) ? retries : 0 },
  );

  const message = explain(result.status, command);
  if (result.status === EXIT.PASS) {
    console.log(message);
  } else {
    console.error(message);
    if (result.attempts > 1) {
      console.error(`Attempts: ${result.attempts}`);
    }
  }
  process.exitCode = result.status;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  main(process.argv.slice(2));
}
