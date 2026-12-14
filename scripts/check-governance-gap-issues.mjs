#!/usr/bin/env node
// Governance gap issue closure check (issue 550).
//
// Local CI validates the Gap-cell format (exactly "None" or a tracking issue/file link). This
// nightly check adds the network-dependent half: it reads the issue numbers referenced by the
// CLAUDE.md governance table and warns when one of them is closed. It is intentionally advisory:
// a closed issue must be noticed and either replaced or the gap removed, but a transient GitHub
// API failure must not page anyone. Requires GITHUB_TOKEN/GH_TOKEN and GITHUB_REPOSITORY or --repo.

import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import process from "node:process";
import { pathToFileURL } from "node:url";

import { governanceGapIssues } from "./check-docs-drift.mjs";

export async function checkIssues(numbers, { repo, token, fetchImpl = fetch }) {
  const warnings = [];
  if (!token || !repo) {
    return { skipped: true, warnings: ["GITHUB_TOKEN or repository is missing; skipped."] };
  }
  for (const number of numbers) {
    let response;
    try {
      response = await fetchImpl(`https://api.github.com/repos/${repo}/issues/${number}`, {
        headers: {
          Authorization: `Bearer ${token}`,
          Accept: "application/vnd.github+json",
          "X-GitHub-Api-Version": "2022-11-28",
        },
      });
    } catch (error) {
      warnings.push(`could not read #${number}: ${error.message}`);
      continue;
    }
    if (!response.ok) {
      warnings.push(`could not read #${number}: HTTP ${response.status}`);
      continue;
    }
    const issue = await response.json();
    if (issue?.state === "closed") {
      warnings.push(`#${number} is closed; update or remove the governance gap that references it.`);
    }
  }
  return { skipped: false, warnings };
}

export async function main(argv = process.argv.slice(2)) {
  let document = "CLAUDE.md";
  let repo = process.env.GITHUB_REPOSITORY || "";
  let token = process.env.GITHUB_TOKEN || process.env.GH_TOKEN || "";
  for (let index = 0; index < argv.length; index += 1) {
    if (argv[index] === "--document") {
      document = argv[index + 1] ?? document;
      index += 1;
    } else if (argv[index] === "--repo") {
      repo = argv[index + 1] ?? "";
      index += 1;
    } else if (argv[index] === "--token") {
      token = argv[index + 1] ?? "";
      index += 1;
    }
  }
  let markdown;
  try {
    markdown = readFileSync(resolve(document), "utf8");
  } catch (error) {
    console.error(`FAIL: cannot read ${document}: ${error.message}`);
    return 1;
  }
  const numbers = governanceGapIssues(markdown);
  if (numbers.length === 0) {
    console.log("Governance gap issue check: no tracking issues referenced.");
    return 0;
  }
  const result = await checkIssues(numbers, { repo, token });
  if (result.skipped) {
    console.log(`Governance gap issue check skipped: ${result.warnings.join(" ")}`);
    return 0;
  }
  result.warnings.forEach((warning) => console.warn(`WARN: ${warning}`));
  console.log(
    `Governance gap issue check finished for ${numbers.length} issue reference(s) with ${result.warnings.length} warning(s).`,
  );
  return 0;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  process.exitCode = await main();
}
