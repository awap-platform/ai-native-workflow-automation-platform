import assert from "node:assert/strict";
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { isProductionTarget, main, parseOverlayImages, validateDod, validatePlanLinks, validatePrereqs, validateRehearsalEvidence, validateRollbackGateFromRoot } from "../go-live-check.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const ENV = { ARGOCD_SERVER: "https://argocd.staging.awap.local", ARGOCD_AUTH_TOKEN: "t", TARGET_ENDPOINT: "https://staging.awap.local/actuator/health", VAULT_ADDR: "https://vault.staging.awap.local" };
const OVERLAY = "images:\n  - name: ghcr.io/awap-platform/awap-backend\n    newTag: staging\n";
const REHEARSAL = { issue: 664, executedAt: "2026-12-22T01:59:02.729Z", environment: "staging", liveCluster: false, riskAcceptance: { required: true, owner: "platform-sre", reason: "no cluster creds" }, signOff: { owner: "platform-sre", timestamp: "2026-12-22T01:59:02.729Z", status: "BLOCKED_ON_SECRETS" }, checks: [{ id: "plan_links", status: "PASS", detail: "ok" }], linksVerified: true, overlayChecked: true, dodValidated: true, rollbackEvidenceGate: "PASS" };

function makeFixture(files) {
  const dir = mkdtempSync(join(tmpdir(), "awap-golive-"));
  for (const [rel, content] of Object.entries(files)) {
    const full = join(dir, rel);
    mkdirSync(dirname(full), { recursive: true });
    writeFileSync(full, content, "utf8");
  }
  return dir;
}

test("prereqs pass with Argo CD secrets, endpoints and immutable overlay", () => {
  assert.deepEqual(validatePrereqs({ env: "staging", mode: "prereq", envVars: ENV, overlayText: OVERLAY }), []);
});

test("prereqs fail with actionable message when Argo CD credentials or endpoints are missing", () => {
  const errors = validatePrereqs({ env: "staging", mode: "prereq", envVars: {}, overlayText: OVERLAY });
  assert.ok(errors.some((e) => e.includes("ARGOCD_SERVER") && e.includes("ARGOCD_AUTH_TOKEN") && e.includes("cd.yml skips")));
  assert.ok(errors.some((e) => e.includes("TARGET_ENDPOINT")));
  assert.ok(errors.some((e) => e.includes("VAULT_ADDR")));
});

test("prereqs reject :latest tags and missing digests in release mode", () => {
  assert.ok(validatePrereqs({ env: "staging", envVars: ENV, overlayText: "images:\n  - name: a/b\n    newTag: latest\n" }).some((e) => e.includes(":latest")));
  assert.ok(validatePrereqs({ env: "prod", envVars: ENV, overlayText: OVERLAY, requireDigest: true }).some((e) => e.includes("sha256")));
  assert.equal(parseOverlayImages(`images:\n  - name: a\n    digest: sha256:${"a".repeat(64)}\n`)[0].digest, `sha256:${"a".repeat(64)}`);
});

test("rehearsal mode refuses production env and production endpoints", () => {
  assert.equal(isProductionTarget("prod", ""), true);
  assert.equal(isProductionTarget("staging", "https://awap.example.com"), true);
  assert.equal(isProductionTarget("staging", "https://argocd.prod.awap.example"), true);
  assert.equal(isProductionTarget("staging", "https://staging.awap.local"), false);
  assert.ok(validatePrereqs({ env: "prod", mode: "rehearsal", envVars: ENV, overlayText: OVERLAY }).some((e) => e.includes("refusing to run rehearsal")));
  assert.ok(validatePrereqs({ env: "staging", mode: "rehearsal", envVars: { ...ENV, TARGET_ENDPOINT: "https://awap.example.com" }, overlayText: OVERLAY }).some((e) => e.includes("awap.example.com")));
});

test("DoD validator accepts evidenced checked items and owned/dated open items", () => {
  const dod = "- [x] Tag pushed — evidence: run 123\n- [ ] Healthy — owner: platform-sre | due: 2027-01-15";
  assert.deepEqual(validateDod(dod), []);
  assert.ok(validateDod(dod, { release: true }).some((e) => e.includes("unchecked DoD item at release time")));
});

test("DoD validator fails on missing owner, invalid date and unevidenced checked items", () => {
  const errors = validateDod("- [ ] No owner\n- [ ] Bad — owner: sre | due: 2027-02-30\n- [x] No evidence");
  assert.ok(errors.some((e) => e.includes("missing owner")));
  assert.ok(errors.some((e) => e.includes("missing valid due date")));
  assert.ok(errors.some((e) => e.includes("lacks evidence")));
});

test("go-live plan links resolve and detect dead or missing required links", () => {
  const planPath = join(ROOT, "docs/go-live-plan.md");
  assert.deepEqual(validatePlanLinks(readFileSync(planPath, "utf8"), planPath, ROOT), []);
  const dir = makeFixture({ "docs/go-live-plan.md": "[broken](missing-runbook.md)\n" });
  try {
    const errors = validatePlanLinks("[broken](missing-runbook.md)\n", join(dir, "docs/go-live-plan.md"), dir);
    assert.ok(errors.some((e) => e.includes("does not exist")));
    assert.ok(errors.some((e) => e.includes("missing required link: release-runbook.md")));
  } finally { rmSync(dir, { recursive: true, force: true }); }
});

test("rollback evidence gate passes for repo and fails when missing", () => {
  assert.deepEqual(validateRollbackGateFromRoot(ROOT), []);
  const empty = makeFixture({});
  try { assert.ok(validateRollbackGateFromRoot(empty).some((e) => e.includes("rollback evidence missing"))); }
  finally { rmSync(empty, { recursive: true, force: true }); }
});

test("rehearsal evidence schema enforces staging scope, risk acceptance and sign-off", () => {
  assert.deepEqual(validateRehearsalEvidence(REHEARSAL), []);
  const errors = validateRehearsalEvidence({ ...REHEARSAL, environment: "prod", riskAcceptance: null, checks: [{ id: "x", status: "FAIL" }], rollbackEvidenceGate: "FAIL" });
  assert.ok(errors.some((e) => e.includes("must be staging")));
  assert.ok(errors.some((e) => e.includes("riskAcceptance")));
  assert.ok(errors.some((e) => e.includes("check failed: x")));
  assert.ok(errors.some((e) => e.includes("rollbackEvidenceGate")));
});

test("CLI enforces prereq, rehearsal guard, release DoD gate and exit-2 on missing input", () => {
  const silent = () => {};
  assert.equal(main(["--mode", "check"], {}, silent, silent), 0);
  assert.equal(main(["--mode", "prereq", "--env", "staging"], {}, silent, silent), 1);
  assert.equal(main(["--mode", "rehearsal", "--env", "prod"], ENV, silent, silent), 1);
  assert.equal(main(["--mode", "check", "--release"], ENV, silent, silent), 1);
  assert.equal(main(["--plan", "docs/does-not-exist.md"], {}, silent, silent), 2);
});
