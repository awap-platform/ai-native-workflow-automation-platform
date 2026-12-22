#!/usr/bin/env node
/**
 * Adopt a fork pull request into an in-repository branch.
 *
 * GitHub does not pass repository secrets to workflows triggered by a pull request from a fork, so
 * the required `Code Quality` and `Dependency Scan` checks fail closed there. This script pushes the
 * fork head commit into a branch inside this repository without rewriting it (authorship is kept)
 * and opens a pull request against `main` that credits the original author. The in-repository pull
 * request then runs every required check with repository secrets.
 *
 * Usage: node scripts/adopt-fork-pr.mjs <pr-number> [--branch <name>] [--title <title>]
 *        [--repo <owner/repo>] [--dry-run] [--close-original]
 *
 * Exit codes: 0 done (or dry run), 1 precondition or remote failure, 2 invalid invocation.
 */
import { spawnSync } from "node:child_process";
import { mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { parseArgs } from "node:util";

export const BRANCH_PREFIX = "adopt/pr-";
const SLUG_MAX = 40;
const TITLE_RE = /^[a-z]+(?:\([a-z0-9-]+\))?!?: \S/;
const REPO_RE = /^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/;

/** Lowercase hyphenated fragment of the pull request title used in the branch name. */
export function slugifyTitle(title) {
  return String(title ?? "")
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/^-+|-+$/g, "")
    .slice(0, SLUG_MAX)
    .replace(/-+$/g, "");
}

/** Throws when the branch name is not a safe git ref or targets the protected branch. */
export function validateBranchName(name) {
  if (typeof name !== "string" || name.length === 0 || name.length > 120) {
    throw new Error("branch name must be 1 to 120 characters");
  }
  if (!/^[A-Za-z0-9._/-]+$/.test(name)) {
    throw new Error(`branch name "${name}" contains unsupported characters`);
  }
  if (name === "main" || name.startsWith("main/")) {
    throw new Error('branch name must not target "main"');
  }
  if (name.includes("..") || name.endsWith("/") || name.startsWith("/")) {
    throw new Error(`branch name "${name}" is not a valid git ref`);
  }
  return name;
}

export function branchNameFor(prNumber, title, override) {
  if (override !== undefined) {
    return validateBranchName(override);
  }
  const slug = slugifyTitle(title);
  return validateBranchName(slug ? `${BRANCH_PREFIX}${prNumber}-${slug}` : `${BRANCH_PREFIX}${prNumber}`);
}

/** Preconditions that make a pull request ineligible for adoption. */
export function adoptionProblems(pr, titleOverride) {
  const problems = [];
  if (pr?.state !== "OPEN") {
    problems.push(`pull request is ${pr?.state ?? "unknown"}, not OPEN`);
  }
  if (pr?.isCrossRepository !== true) {
    problems.push("pull request is not from a fork (isCrossRepository is false)");
  }
  if (pr?.baseRefName !== "main") {
    problems.push(`pull request targets "${pr?.baseRefName}", expected "main"`);
  }
  if (titleOverride !== undefined && !TITLE_RE.test(titleOverride)) {
    problems.push(`--title "${titleOverride}" is not a Conventional Commit subject`);
  }
  if (titleOverride === undefined && !TITLE_RE.test(String(pr?.title ?? ""))) {
    problems.push("pull request title is not a Conventional Commit subject; pass --title");
  }
  if (!pr?.author?.login) {
    problems.push("pull request has no author login to credit");
  }
  return problems;
}

/** Body for the adopted pull request: author credit first, then the original description. */
export function buildAdoptedBody({ author, prNumber, body }) {
  const credit = `Originally authored by @${author} in #${prNumber}. Adopted into an in-repository branch without rewriting the commits so the secret-backed required checks can run; see docs/repository-governance.md.`;
  const original = String(body ?? "").trim();
  return original ? `${credit}\n\n---\n\n${original}` : credit;
}

function usage() {
  return [
    "Usage: node scripts/adopt-fork-pr.mjs <pr-number> [options]",
    "Options:",
    "  --branch <name>     In-repository branch to push (default adopt/pr-<n>-<slug>)",
    "  --title <title>     Pull request title when the fork title is not conventional",
    "  --repo <owner/repo> Target repository (default from `gh repo view`)",
    "  --dry-run           Print the planned commands without changing anything",
    "  --close-original    Close the fork pull request with a link to the adopted one",
  ].join("\n");
}

function defaultRun(command, args) {
  return spawnSync(command, args, { encoding: "utf8" });
}

function commandError(command, args, result) {
  if (result.error) {
    return new Error(`${command} ${args[0]} could not start: ${result.error.message}`);
  }
  const detail = String(result.stderr ?? "").trim() || `exit ${result.status}`;
  return new Error(`${command} ${args.join(" ")} failed: ${detail}`);
}

export function main(argv = process.argv.slice(2), io = {}) {
  const run = io.run ?? defaultRun;
  const log = io.log ?? console.log;
  const error = io.error ?? console.error;
  let parsed;
  try {
    parsed = parseArgs({
      args: argv,
      allowPositionals: true,
      options: {
        branch: { type: "string" },
        title: { type: "string" },
        repo: { type: "string" },
        "dry-run": { type: "boolean", default: false },
        "close-original": { type: "boolean", default: false },
        help: { type: "boolean", short: "h", default: false },
      },
    });
  } catch (e) {
    error(`adopt-fork-pr: ${e.message}`);
    error(usage());
    return 2;
  }
  const values = parsed.values;
  if (values.help) {
    log(usage());
    return 0;
  }
  if (parsed.positionals.length !== 1) {
    error("adopt-fork-pr: exactly one pull request number is required");
    error(usage());
    return 2;
  }
  const prNumber = Number(parsed.positionals[0]);
  if (!Number.isInteger(prNumber) || prNumber <= 0) {
    error(`adopt-fork-pr: invalid pull request number "${parsed.positionals[0]}"`);
    return 2;
  }
  if (values.repo !== undefined && !REPO_RE.test(values.repo)) {
    error(`adopt-fork-pr: invalid repository "${values.repo}"`);
    return 2;
  }
  if (values.branch !== undefined) {
    try {
      validateBranchName(values.branch);
    } catch (e) {
      error(`adopt-fork-pr: ${e.message}`);
      return 2;
    }
  }
  if (values.title !== undefined && !TITLE_RE.test(values.title)) {
    error(`adopt-fork-pr: --title "${values.title}" is not a Conventional Commit subject`);
    return 2;
  }

  const gh = (args) => {
    const result = run("gh", args);
    if (result.error || result.status !== 0) {
      throw commandError("gh", args, result);
    }
    return String(result.stdout ?? "").trim();
  };
  const git = (args) => {
    const result = run("git", args);
    if (result.error || result.status !== 0) {
      throw commandError("git", args, result);
    }
    return String(result.stdout ?? "").trim();
  };

  try {
    const repo = values.repo ?? gh(["repo", "view", "--json", "nameWithOwner", "-q", ".nameWithOwner"]);
    if (!REPO_RE.test(repo)) {
      throw new Error(`resolved repository "${repo}" is not owner/name`);
    }
    let pr;
    try {
      pr = JSON.parse(
        gh([
          "pr", "view", String(prNumber), "--repo", repo, "--json",
          "number,title,body,author,state,isCrossRepository,baseRefName,headRefName",
        ]),
      );
    } catch (e) {
      throw new Error(`could not read pull request #${prNumber}: ${e.message}`);
    }
    const problems = adoptionProblems(pr, values.title);
    if (problems.length > 0) {
      error(`adopt-fork-pr: pull request #${prNumber} cannot be adopted:`);
      for (const problem of problems) {
        error(`  - ${problem}`);
      }
      return 1;
    }
    let branch;
    try {
      branch = branchNameFor(prNumber, values.title ?? pr.title, values.branch);
    } catch (e) {
      error(`adopt-fork-pr: ${e.message}`);
      return 2;
    }
    const effectiveTitle = values.title ?? pr.title;
    const adoptedBody = buildAdoptedBody({ author: pr.author.login, prNumber, body: pr.body });
    const fetchArgs = ["fetch", "--no-tags", "origin", `pull/${prNumber}/head`];
    const pushArgs = ["push", "origin", `FETCH_HEAD:refs/heads/${branch}`];

    const existing = run("git", ["ls-remote", "--exit-code", "--heads", "origin", `refs/heads/${branch}`]);
    if (existing.error) {
      throw commandError("git", ["ls-remote"], existing);
    }
    if (existing.status === 0) {
      error(`adopt-fork-pr: branch "${branch}" already exists on origin; pick another name with --branch`);
      return 1;
    }
    if (existing.status !== 2) {
      throw commandError("git", ["ls-remote", "--exit-code", "--heads", "origin", `refs/heads/${branch}`], existing);
    }

    if (values["dry-run"]) {
      log(`[dry-run] git ${fetchArgs.join(" ")}`);
      log(`[dry-run] git ${pushArgs.join(" ")}`);
      log(`[dry-run] gh pr create --repo ${repo} --base main --head ${branch} --title "${effectiveTitle}" --body-file <generated body>`);
      if (values["close-original"]) {
        log(`[dry-run] gh pr close ${prNumber} --repo ${repo} --comment "Adopted into <new pull request URL> so the required checks can run with repository secrets."`);
      }
      return 0;
    }

    git(fetchArgs);
    git(pushArgs);
    const directory = mkdtempSync(join(tmpdir(), "awap-adopt-"));
    let url;
    try {
      const bodyFile = join(directory, "body.md");
      writeFileSync(bodyFile, `${adoptedBody}\n`, "utf8");
      url = gh([
        "pr", "create", "--repo", repo, "--base", "main", "--head", branch,
        "--title", effectiveTitle, "--body-file", bodyFile,
      ]);
    } finally {
      rmSync(directory, { recursive: true, force: true });
    }
    if (!/^https?:\/\//.test(url)) {
      throw new Error(`gh pr create did not return a pull request URL: ${url}`);
    }
    log(`Adopted pull request #${prNumber} into ${url}`);
    if (values["close-original"]) {
      gh([
        "pr", "close", String(prNumber), "--repo", repo, "--comment",
        `Adopted into ${url} so the required checks can run with repository secrets. The commits and authorship are preserved.`,
      ]);
      log(`Closed #${prNumber} with a link to ${url}`);
    } else {
      log(`Close the fork pull request after review with: gh pr close ${prNumber} --repo ${repo} --comment "Adopted into ${url}"`);
    }
    return 0;
  } catch (e) {
    error(`adopt-fork-pr: ${e.message}`);
    return 1;
  }
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? "").href) {
  process.exitCode = main();
}
