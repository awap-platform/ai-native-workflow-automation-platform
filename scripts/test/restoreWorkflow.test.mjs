import assert from "node:assert/strict";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { parse } from "yaml";
import { validateRestoreWorkflow } from "../lib/restore-workflow.mjs";

const workflowPath = ".github/workflows/restore-drill.yml";
const workflowText = () => readFileSync(workflowPath, "utf8");
const workflowDoc = () => parse(workflowText());

test("restoreWorkflow.test.mjs asserts the drill step has no continue-on-error and the mandatory workflow is valid", () => {
  assert.doesNotMatch(workflowText(), /continue-on-error/);
  assert.deepEqual(validateRestoreWorkflow(workflowDoc()), []);
  const doc = workflowDoc();
  assert.equal(doc.jobs["restore-drill"].steps.some((step) => "continue-on-error" in step), false);
});

test("restoreWorkflow.test.mjs fails when continue-on-error is re-added to the drill", () => {
  const doc = workflowDoc();
  const step = doc.jobs["restore-drill"].steps.find((candidate) => /run restore drill/i.test(candidate.name ?? ""));
  step["continue-on-error"] = true;
  assert.match(validateRestoreWorkflow(doc).join("\n"), /continue-on-error must not appear/);
});

test("restoreWorkflow.test.mjs asserts a backup fetch step precedes the drill and an evidence upload is unconditional", () => {
  const doc = workflowDoc();
  const steps = doc.jobs["restore-drill"].steps;
  const fetchIndex = steps.findIndex((step) => /fetch.*backup/i.test(step.name ?? ""));
  const drillIndex = steps.findIndex((step) => /run restore drill/i.test(step.name ?? ""));
  const upload = steps.find((step) => /upload.*evidence/i.test(step.name ?? ""));
  assert.ok(fetchIndex >= 0 && fetchIndex < drillIndex);
  assert.equal(upload.if, "always()");
  assert.equal(steps[steps.indexOf(upload) - 1], steps[drillIndex]);
});

test("restoreWorkflow.test.mjs fails when the backup fetch step is removed", () => {
  const doc = workflowDoc();
  doc.jobs["restore-drill"].steps = doc.jobs["restore-drill"].steps.filter(
    (step) => !/fetch.*backup/i.test(step.name ?? ""),
  );
  assert.match(validateRestoreWorkflow(doc).join("\n"), /backup fetch step is missing/);
});

test("restoreWorkflow.test.mjs fails when the evidence upload gains a success-only condition or loses its path", () => {
  const doc = workflowDoc();
  const upload = doc.jobs["restore-drill"].steps.find((step) => /upload.*evidence/i.test(step.name ?? ""));
  upload.if = "success()";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /must be unconditional/);
  assert.match(validateRestoreWorkflow(doc).join("\n"), /success-only/);
  upload.if = "always()";
  upload.with.path = "docs/release/evidence/restore-rto-*.json";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /JSON and Markdown/);
});

test("restoreWorkflow.test.mjs fails when the fetch path can point outside the drill bucket prefix or loses credential preflight", () => {
  const doc = workflowDoc();
  const fetch = doc.jobs["restore-drill"].steps.find((step) => /fetch.*backup/i.test(step.name ?? ""));
  fetch.env.DRILL_BUCKET_PREFIX = "awap-postgres-backups/drills";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /inside the awap-drill-backups\/drills/);

  delete fetch.env.DRILL_BUCKET_PREFIX;
  fetch.run = "scripts/fetch-drill-backup.sh --destination backups --prefix ${{ inputs.bucket }}";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /must not accept an untrusted bucket path input/);

  fetch.run = "mc cp drillstore/prod backups";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /must invoke scripts\/fetch-drill-backup\.sh/);

  const doc2 = workflowDoc();
  doc2.jobs["restore-drill"].steps = doc2.jobs["restore-drill"].steps.filter(
    (step) => !/backup credentials/i.test(step.name ?? ""),
  );
  assert.match(validateRestoreWorkflow(doc2).join("\n"), /credential preflight step is missing/);
});

test("restoreWorkflow.test.mjs fails when ordering, drill command, reminder job or schedules are mutated", () => {
  let doc = workflowDoc();
  const steps = doc.jobs["restore-drill"].steps;
  const fetchIndex = steps.findIndex((step) => /fetch.*backup/i.test(step.name ?? ""));
  const [fetch] = steps.splice(fetchIndex, 1);
  const drillIndex = steps.findIndex((step) => /run restore drill/i.test(step.name ?? ""));
  steps.splice(drillIndex + 1, 0, fetch);
  assert.match(validateRestoreWorkflow(doc).join("\n"), /backup fetch step must precede the restore drill/);

  doc = workflowDoc();
  const preflight = doc.jobs["restore-drill"].steps.find((step) => /backup credentials/i.test(step.name ?? ""));
  doc.jobs["restore-drill"].steps = doc.jobs["restore-drill"].steps.filter((step) => step !== preflight);
  doc.jobs["restore-drill"].steps.push(preflight);
  assert.match(validateRestoreWorkflow(doc).join("\n"), /credential preflight must precede the backup fetch/);

  doc = workflowDoc();
  doc.jobs["restore-drill"].steps.find((step) => /run restore drill/i.test(step.name ?? "")).run = "echo ok";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /must invoke scripts\/restore-drill\.sh/);

  doc = workflowDoc();
  delete doc.jobs["restore-drill"].steps.find((step) => /run restore drill/i.test(step.name ?? "")).env
    .BACKUP_ENCRYPTION_KEY;
  assert.match(validateRestoreWorkflow(doc).join("\n"), /decrypt with DRILL_BACKUP_ENCRYPTION_KEY/);

  doc = workflowDoc();
  delete doc.jobs["quarterly-reminder"];
  assert.match(validateRestoreWorkflow(doc).join("\n"), /quarterly-reminder job is missing/);

  doc = workflowDoc();
  doc.jobs["quarterly-reminder"].permissions.issues = "read";
  doc.jobs["quarterly-reminder"].steps[1].run = "echo skip";
  const reminderErrors = validateRestoreWorkflow(doc).join("\n");
  assert.match(reminderErrors, /quarterly reminder job must invoke/);
  assert.match(reminderErrors, /issues: write permission/);

  doc = workflowDoc();
  const on = doc.on ?? doc[true];
  on.schedule = on.schedule.filter((entry) => !entry.cron.includes("1,4,7,10"));
  assert.match(validateRestoreWorkflow(doc).join("\n"), /weekly drill schedule|quarterly reminder schedule/);

  doc = workflowDoc();
  doc.jobs["restore-drill"].steps = doc.jobs["restore-drill"].steps.filter((step) => !/upload.*evidence/i.test(step.name ?? ""));
  assert.match(validateRestoreWorkflow(doc).join("\n"), /evidence upload step is missing/);

  doc = workflowDoc();
  const upload = doc.jobs["restore-drill"].steps.find((step) => /upload.*evidence/i.test(step.name ?? ""));
  upload.uses = "actions/cache@v4";
  upload.with.path = "docs/release/evidence/restore-rto-*.json\nrestore-rto-*.md";
  assert.match(validateRestoreWorkflow(doc).join("\n"), /must use actions\/upload-artifact/);
});

function fakeMc(dir, { mode = "ok" } = {}) {
  const log = join(dir, "mc.log");
  const mc = join(dir, "fake-mc");
  writeFileSync(
    mc,
    `#!/bin/sh
echo "$@" >> "${log}"
if [ "${mode}" = "alias-fail" ] && [ "$1" = "alias" ]; then exit 1; fi
if [ "${mode}" = "cp-fail" ] && [ "$1" = "cp" ]; then exit 1; fi
if [ "${mode}" = "empty" ] && [ "$1" = "cp" ]; then exit 0; fi
if [ "$1" = "cp" ]; then
  mkdir -p "$4"
  echo "dump-bytes" > "$4/awap-latest.dump.gz"
fi
exit 0
`,
  );
  chmodSync(mc, 0o755);
  return { mc, log };
}

function runFetch(args, env) {
  return spawnSync("sh", ["scripts/fetch-drill-backup.sh", ...args], {
    encoding: "utf8",
    env: { ...process.env, ...env },
  });
}

test("restoreWorkflow.test.mjs fetch script downloads the latest drill backup only from the drill bucket prefix", () => {
  const dir = mkdtempSync(join(tmpdir(), "fetch-drill-"));
  try {
    const { mc, log } = fakeMc(dir);
    const dest = join(dir, "backups");
    const result = runFetch(["--destination", dest], {
      MC_CMD: mc,
      DR_BACKUP_ACCESS_KEY: "drill-key",
      DR_BACKUP_SECRET_KEY: "drill-secret",
      DRILL_BACKUP_ENDPOINT: "http://minio:9000",
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /awap-latest\.dump\.gz/);
    assert.match(readFileSync(log, "utf8"), /alias set drillstore http:\/\/minio:9000/);
    assert.match(readFileSync(log, "utf8"), /cp --recursive drillstore\/awap-drill-backups\/drills\/ /);
    assert.ok(existsSync(join(dest, "awap-latest.dump.gz")));
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("restoreWorkflow.test.mjs fetch script rejects missing secrets, bad prefixes, empty and failed downloads", () => {
  const dir = mkdtempSync(join(tmpdir(), "fetch-drill-bad-"));
  try {
    const { mc, log } = fakeMc(dir);
    const base = { MC_CMD: mc, DR_BACKUP_ACCESS_KEY: "k", DR_BACKUP_SECRET_KEY: "s" };
    const missing = runFetch(["--destination", join(dir, "b1")], { MC_CMD: mc, DR_BACKUP_ACCESS_KEY: "", DR_BACKUP_SECRET_KEY: "" });
    assert.equal(missing.status, 1);
    assert.match(missing.stderr, /missing restore drill backup credentials/);

    for (const prefix of [
      "awap-postgres-backups/drills",
      "awap-drill-backups/../prod",
      "/awap-drill-backups/drills",
      "awap-drill-backups/drills//x",
      "awap-drill-backups/drills\\x",
    ]) {
      const bad = runFetch(["--destination", join(dir, "b2")], { ...base, DRILL_BUCKET_PREFIX: prefix });
      assert.equal(bad.status, 1, prefix);
      assert.match(bad.stderr, /outside the awap-drill-backups\/drills|invalid path segment/);
    }
    assert.equal(existsSync(log), false);

    const emptyMs = fakeMc(join(dir), { mode: "empty" });
    const empty = runFetch(["--destination", join(dir, "b3")], { ...base, MC_CMD: emptyMs.mc });
    assert.equal(empty.status, 1);
    assert.match(empty.stderr, /no backup file was found/);

    const aliasFail = fakeMc(dir, { mode: "alias-fail" });
    const alias = runFetch(["--destination", join(dir, "b4")], { ...base, MC_CMD: aliasFail.mc });
    assert.equal(alias.status, 1);
    assert.match(alias.stderr, /could not configure drill object-store client/);

    const cpFail = fakeMc(dir, { mode: "cp-fail" });
    const cp = runFetch(["--destination", join(dir, "b5")], { ...base, MC_CMD: cpFail.mc });
    assert.equal(cp.status, 1);
    assert.match(cp.stderr, /could not download backups/);

    assert.equal(runFetch(["--unknown"], base).status, 2);
    assert.equal(runFetch(["--destination"], base).status, 2);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

function fakeGh(dir, { listOutput = "" } = {}) {
  const log = join(dir, "gh.log");
  const gh = join(dir, "fake-gh");
  writeFileSync(
    gh,
    `#!/bin/sh
echo "$@" >> "${log}"
case "$1 $2" in
  "issue list") printf '%s\\n' "${listOutput}"; exit 0 ;;
  "issue create"|"issue comment") exit 0 ;;
  *) exit 1 ;;
esac
`,
  );
  chmodSync(gh, 0o755);
  return { gh, log };
}

test("restoreWorkflow.test.mjs quarterly reminder job opens a tracking issue when evidence is missing", () => {
  const dir = mkdtempSync(join(tmpdir(), "quarter-reminder-"));
  try {
    const evidence = join(dir, "evidence");
    const { gh, log } = fakeGh(dir);
    const result = spawnSync("sh", ["scripts/check-restore-drill-quarter.sh", "2026-Q4"], {
      encoding: "utf8",
      env: { ...process.env, GH_CMD: gh, EVIDENCE_DIR: evidence, GITHUB_REPOSITORY: "awap-platform/repo" },
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /opened tracking issue for 2026-Q4/);
    const calls = readFileSync(log, "utf8");
    assert.match(calls, /issue list --repo awap-platform\/repo --state open --search Quarterly restore drill 2026-Q4 in:title/);
    assert.match(calls, /issue create --repo awap-platform\/repo --title Quarterly restore drill 2026-Q4 is missing/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("restoreWorkflow.test.mjs quarterly reminder job updates an existing issue and does not duplicate it", () => {
  const dir = mkdtempSync(join(tmpdir(), "quarter-existing-"));
  try {
    const { gh, log } = fakeGh(join(dir), { listOutput: "12" });
    const result = spawnSync("sh", ["scripts/check-restore-drill-quarter.sh", "2026-Q1"], {
      encoding: "utf8",
      env: { ...process.env, GH_CMD: gh, EVIDENCE_DIR: join(dir, "missing") },
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /updated existing tracking issue #12 for 2026-Q1/);
    const calls = readFileSync(log, "utf8");
    assert.match(calls, /issue comment 12/);
    assert.doesNotMatch(calls, /issue create/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("restoreWorkflow.test.mjs quarterly reminder job does nothing when evidence for the quarter exists and ignores malformed files", () => {
  const dir = mkdtempSync(join(tmpdir(), "quarter-evidence-"));
  try {
    const { gh, log } = fakeGh(dir);
    const evidence = join(dir, "evidence");
    writeFileSync(join(dir, "dummy"), "x");
    // Create the evidence directory and a valid file for Q4, plus malformed files in other quarters.
    spawnSync("mkdir", ["-p", evidence]);
    writeFileSync(
      join(evidence, "restore-rto-20261223T132103Z-abcdef123456-run1.json"),
      JSON.stringify({ generatedAtUtc: "2026-12-23T13:21:03Z" }),
    );
    writeFileSync(join(evidence, "restore-rto-20260101T000000Z-bad.json"), "not-json");
    writeFileSync(
      join(evidence, "restore-rto-20260401T000000Z-other.json"),
      JSON.stringify({ generatedAtUtc: "2026-04-01T00:00:00Z" }),
    );
    const result = spawnSync("sh", ["scripts/check-restore-drill-quarter.sh", "2026-Q4"], {
      encoding: "utf8",
      env: { ...process.env, GH_CMD: gh, EVIDENCE_DIR: evidence },
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /2026-Q4 restore drill evidence is present/);
    assert.equal(existsSync(log), false, "no GitHub calls when evidence is present");

    const invalid = spawnSync("sh", ["scripts/check-restore-drill-quarter.sh", "2026-Q9"], { encoding: "utf8" });
    assert.equal(invalid.status, 2);

    const dir2 = mkdtempSync(join(tmpdir(), "quarter-malformed-"));
    try {
      const gh2 = fakeGh(dir2);
      const ev2 = join(dir2, "evidence");
      spawnSync("mkdir", ["-p", ev2]);
      writeFileSync(join(ev2, "restore-rto-bad.json"), "not-json");
      writeFileSync(join(ev2, "restore-rto-20260101T000000Z-x.json"), JSON.stringify({ generatedAtUtc: "not-a-date" }));
      const missing = spawnSync("sh", ["scripts/check-restore-drill-quarter.sh", "2026-Q1"], {
        encoding: "utf8",
        env: { ...process.env, GH_CMD: gh2.gh, EVIDENCE_DIR: ev2 },
      });
      assert.equal(missing.status, 0, missing.stderr);
      assert.match(missing.stdout, /opened tracking issue for 2026-Q1/);
    } finally {
      rmSync(dir2, { recursive: true, force: true });
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
