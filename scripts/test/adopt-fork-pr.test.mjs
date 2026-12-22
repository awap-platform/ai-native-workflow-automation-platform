import assert from "node:assert/strict";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import test from "node:test";
import {
  BRANCH_PREFIX,
  adoptionProblems,
  branchNameFor,
  buildAdoptedBody,
  main,
  slugifyTitle,
  validateBranchName,
} from "../adopt-fork-pr.mjs";

const GOOD_PR = {
  number: 676,
  title: "feat(release): add production go-live plan and verifiable DoD check",
  body: "Original pull request description.",
  author: { login: "zt90nqm" },
  state: "OPEN",
  isCrossRepository: true,
  baseRefName: "main",
  headRefName: "fix/add-production-live-plan",
};

function fakeRunner({ pr = GOOD_PR, existingBranch = false, createOutput, failOn } = {}) {
  const calls = [];
  let capturedBody = null;
  let capturedBodyPath = null;
  const run = (command, args) => {
    calls.push({ command, args });
    const key = `${command} ${args[0]}`;
    if (failOn?.key === key) {
      return { status: failOn.status ?? 1, stderr: failOn.stderr ?? "boom", stdout: "" };
    }
    if (command === "gh" && args[0] === "repo") {
      return { status: 0, stdout: "awap-platform/ai-native-workflow-automation-platform\n" };
    }
    if (command === "gh" && args[0] === "pr" && args[1] === "view") {
      return { status: 0, stdout: JSON.stringify(pr) };
    }
    if (command === "git" && args[0] === "ls-remote") {
      return existingBranch ? { status: 0, stdout: "abc\trefs/heads/adopt\n" } : { status: 2, stdout: "" };
    }
    if (command === "gh" && args[0] === "pr" && args[1] === "create") {
      capturedBodyPath = args[args.indexOf("--body-file") + 1];
      capturedBody = readFileSync(capturedBodyPath, "utf8");
      return {
        status: 0,
        stdout: createOutput ?? "https://github.com/awap-platform/ai-native-workflow-automation-platform/pull/700\n",
      };
    }
    return { status: 0, stdout: "" };
  };
  return {
    run,
    calls,
    get capturedBody() {
      return capturedBody;
    },
    get capturedBodyPath() {
      return capturedBodyPath;
    },
  };
}

function label(call) {
  const sub = call.command === "gh" && (call.args[0] === "pr" || call.args[0] === "repo") ? `${call.args[0]} ${call.args[1]}` : call.args[0];
  return `${call.command} ${sub}`;
}

function ioFor(runner) {
  const logs = [];
  const errors = [];
  return {
    run: runner.run,
    log: (message) => logs.push(message),
    error: (message) => errors.push(message),
    logs,
    errors,
  };
}

test("branch names use a bounded title slug and reject unsafe overrides", () => {
  assert.equal(slugifyTitle(GOOD_PR.title), "feat-release-add-production-go-live-plan");
  assert.equal(BRANCH_PREFIX, "adopt/pr-");
  assert.equal(branchNameFor(676, GOOD_PR.title), "adopt/pr-676-feat-release-add-production-go-live-plan");
  assert.equal(branchNameFor(676, "!!!", undefined), "adopt/pr-676");
  assert.equal(branchNameFor(676, GOOD_PR.title, "adopt/custom"), "adopt/custom");
  for (const bad of ["main", "main/x", "bad name", "a..b", "../x", "", "/lead", "trail/"]) {
    assert.throws(() => validateBranchName(bad), /branch name/, `expected ${JSON.stringify(bad)} to be rejected`);
  }
});

test("adoptionProblems reports every precondition that blocks adoption", () => {
  assert.deepEqual(adoptionProblems(GOOD_PR), []);
  assert.deepEqual(adoptionProblems(GOOD_PR, "fix(release): retitled subject"), []);
  assert.deepEqual(adoptionProblems({ ...GOOD_PR, title: "Not conventional" }, "fix(release): retitled"), []);

  const problems = adoptionProblems({
    ...GOOD_PR,
    state: "CLOSED",
    isCrossRepository: false,
    baseRefName: "release",
    title: "plain title",
    author: null,
  });
  assert.equal(problems.length, 5);
  assert.ok(problems.some((p) => p.includes("CLOSED, not OPEN")));
  assert.ok(problems.some((p) => p.includes("not from a fork")));
  assert.ok(problems.some((p) => p.includes('targets "release"')));
  assert.ok(problems.some((p) => p.includes("Conventional Commit")));
  assert.ok(problems.some((p) => p.includes("no author login")));
  assert.ok(adoptionProblems(GOOD_PR, "bad title").some((p) => p.includes("--title")));
});

test("the adopted body credits the fork author and keeps the original description", () => {
  const body = buildAdoptedBody({ author: "zt90nqm", prNumber: 676, body: "  Original text  " });
  assert.match(body, /^Originally authored by @zt90nqm in #676\./);
  assert.ok(body.endsWith("---\n\nOriginal text"));
  assert.equal(buildAdoptedBody({ author: "zt90nqm", prNumber: 676, body: "" }).includes("---"), false);
});

test("main adopts the fork head into an in-repository branch and cleans up its body file", () => {
  const runner = fakeRunner();
  const io = ioFor(runner);
  assert.equal(main(["676"], io), 0);

  assert.deepEqual(runner.calls.map(label), [
    "gh repo view",
    "gh pr view",
    "git ls-remote",
    "git fetch",
    "git push",
    "gh pr create",
  ]);
  assert.deepEqual(runner.calls[3].args, ["fetch", "--no-tags", "origin", "pull/676/head"]);
  assert.deepEqual(runner.calls[4].args, [
    "push",
    "origin",
    "FETCH_HEAD:refs/heads/adopt/pr-676-feat-release-add-production-go-live-plan",
  ]);
  assert.ok(runner.capturedBody.startsWith("Originally authored by @zt90nqm in #676."));
  assert.ok(runner.capturedBody.includes("Original pull request description."));
  assert.equal(existsSync(runner.capturedBodyPath), false, "the temporary body file must be removed");
  assert.ok(io.logs.some((line) => line.includes("pull/700")));
  assert.ok(io.logs.some((line) => line.startsWith("Close the fork pull request")));
  assert.equal(runner.calls.some((c) => c.args[0] === "close"), false);
});

test("--branch and --title overrides are passed through to the push and the new pull request", () => {
  const runner = fakeRunner();
  const io = ioFor(runner);
  assert.equal(main(["676", "--branch", "adopt/custom", "--title", "fix(release): corrected subject"], io), 0);
  assert.deepEqual(runner.calls.find((c) => c.command === "git" && c.args[0] === "push").args, [
    "push",
    "origin",
    "FETCH_HEAD:refs/heads/adopt/custom",
  ]);
  const create = runner.calls.find((c) => c.command === "gh" && c.args[0] === "pr" && c.args[1] === "create");
  assert.deepEqual(
    create.args.slice(create.args.indexOf("--head"), create.args.indexOf("--head") + 4),
    ["--head", "adopt/custom", "--title", "fix(release): corrected subject"],
  );
});

test("--close-original closes the fork pull request with a link to the adopted one", () => {
  const runner = fakeRunner();
  const io = ioFor(runner);
  assert.equal(main(["676", "--repo", "awap-platform/ai-native-workflow-automation-platform", "--close-original"], io), 0);
  const closeCall = runner.calls.find((c) => c.command === "gh" && c.args[0] === "pr" && c.args[1] === "close");
  assert.ok(closeCall);
  assert.ok(closeCall.args.includes("676"));
  const comment = closeCall.args[closeCall.args.length - 1];
  assert.match(comment, /Adopted into https:\/\/github\.com\/awap-platform\/ai-native-workflow-automation-platform\/pull\/700/);
  assert.equal(runner.calls.some((c) => c.command === "gh" && c.args[0] === "repo"), false, "--repo skips repo resolution");
});

test("--dry-run prints the plan and performs no write", () => {
  const runner = fakeRunner();
  const io = ioFor(runner);
  assert.equal(main(["676", "--dry-run", "--close-original"], io), 0);
  assert.deepEqual(runner.calls.map(label), ["gh repo view", "gh pr view", "git ls-remote"]);
  assert.equal(runner.capturedBodyPath, null);
  assert.ok(io.logs.some((line) => line === "[dry-run] git fetch --no-tags origin pull/676/head"));
  assert.ok(io.logs.some((line) => line.startsWith("[dry-run] git push origin FETCH_HEAD:refs/heads/adopt/pr-676-")));
  assert.ok(io.logs.some((line) => line.startsWith("[dry-run] gh pr create --repo")));
  assert.ok(io.logs.some((line) => line.startsWith("[dry-run] gh pr close 676")));
});

test("an existing branch, a same-repo pull request or a failed lookup are refused", () => {
  const existing = fakeRunner({ existingBranch: true });
  const existingIo = ioFor(existing);
  assert.equal(main(["676"], existingIo), 1);
  assert.ok(existingIo.errors.some((e) => e.includes("already exists")));
  assert.equal(existing.calls.some((c) => c.command === "git" && c.args[0] === "fetch"), false);

  const sameRepo = fakeRunner({ pr: { ...GOOD_PR, isCrossRepository: false } });
  const sameRepoIo = ioFor(sameRepo);
  assert.equal(main(["676"], sameRepoIo), 1);
  assert.ok(sameRepoIo.errors.some((e) => e.includes("not from a fork")));
  assert.equal(sameRepo.calls.some((c) => c.command === "gh" && c.args[1] === "create"), false);

  const failedView = fakeRunner({ failOn: { key: "gh pr", stderr: "HTTP 404" } });
  const failedViewIo = ioFor(failedView);
  assert.equal(main(["676"], failedViewIo), 1);
  assert.ok(failedViewIo.errors.some((e) => e.includes("could not read pull request")));

  const missingUrl = fakeRunner({ createOutput: "not-a-url" });
  const missingUrlIo = ioFor(missingUrl);
  assert.equal(main(["676"], missingUrlIo), 1);
  assert.ok(missingUrlIo.errors.some((e) => e.includes("did not return a pull request URL")));
});

test("invalid invocations exit 2 before any remote call", () => {
  const cases = [
    [[], "exactly one pull request number"],
    [["676", "677"], "exactly one pull request number"],
    [["abc"], "invalid pull request number"],
    [["0"], "invalid pull request number"],
    [["676", "--repo", "bad repo"], "invalid repository"],
    [["676", "--branch", "main"], '"main"'],
    [["676", "--title", "Bad title"], "not a Conventional Commit subject"],
    [["676", "--unknown"], "Unknown option"],
  ];
  for (const [argv, message] of cases) {
    const runner = fakeRunner();
    const io = ioFor(runner);
    assert.equal(main(argv, io), 2, `argv ${JSON.stringify(argv)}`);
    assert.ok(io.errors.some((line) => line.includes(message)), `expected "${message}" in ${JSON.stringify(io.errors)}`);
    assert.equal(runner.calls.length, 0, "invalid invocation must not call gh or git");
  }
  const helpRunner = fakeRunner();
  const helpIo = ioFor(helpRunner);
  assert.equal(main(["--help"], helpIo), 0);
  assert.ok(helpIo.logs.join("\n").includes("Usage: node scripts/adopt-fork-pr.mjs"));
});

test("no workflow relies on pull_request_target, which GitHub restricts on public repositories", () => {
  const directory = new URL("../../.github/workflows/", import.meta.url);
  const offenders = readdirSync(directory)
    .filter((file) => file.endsWith(".yml"))
    .filter((file) => readFileSync(new URL(file, directory), "utf8").includes("pull_request_target"));
  assert.deepEqual(offenders, []);
});
