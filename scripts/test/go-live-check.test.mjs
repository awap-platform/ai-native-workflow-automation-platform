import assert from "node:assert/strict";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import {
  GENERATOR_ID,
  isProductionTarget,
  main,
  validateDod,
  validateOverlayFile,
  validatePlanLinks,
  validatePrereqs,
  validateRehearsalEvidence,
  validateRollbackGateFromRoot,
} from "../go-live-check.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "../..");
const ENV = {
  ARGOCD_SERVER: "https://argocd.staging.awap.local",
  ARGOCD_AUTH_TOKEN: "t",
  TARGET_ENDPOINT: "https://staging.awap.local/actuator/health",
  VAULT_ADDR: "https://vault.staging.awap.local",
};
const OVERLAY = "images:\n  - name: ghcr.io/awap-platform/awap-backend\n    newTag: staging\n";
const PENDING_REHEARSAL = {
  generatedBy: GENERATOR_ID,
  executedAt: "2026-12-22T01:59:02.729Z",
  environment: "staging",
  liveCluster: false,
  riskAcceptance: { required: true, status: "PENDING", owner: null, reason: "no cluster creds" },
  signOff: { status: "PENDING", owner: null, timestamp: null, requiredRole: "platform-sre" },
  checks: [{ id: "plan_links", status: "PASS", detail: "ok" }],
  linksVerified: true,
  overlayChecked: true,
  dodValidated: true,
  rollbackEvidenceGate: "PASS",
};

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

test("overlay validation rejects :latest, missing digests in release mode, and unpatched managed.invalid", () => {
  assert.ok(validatePrereqs({ env: "staging", envVars: ENV, overlayText: "images:\n  - name: a/b\n    newTag: latest\n" }).some((e) => e.includes(":latest")));
  assert.ok(validatePrereqs({ env: "prod", envVars: ENV, overlayText: OVERLAY, requireDigest: true }).some((e) => e.includes("sha256")));
  const digestOverlay = `images:\n  - name: ghcr.io/awap-platform/awap-backend\n    newName: ghcr.io/awap-platform/awap-backend\n    digest: sha256:${"a".repeat(64)}\n`;
  assert.deepEqual(validateOverlayFile({ env: "prod", overlayText: digestOverlay, requireDigest: true }), []);

  const unpatched = makeFixture({
    "infra/k8s/platform/managed/dependencies.yaml": "apiVersion: v1\nkind: Service\nmetadata:\n  name: postgres\nspec:\n  type: ExternalName\n  externalName: managed.invalid\n",
    "infra/k8s/overlays/staging/kustomization.yaml": `resources:\n  - ../../platform/managed\n${OVERLAY}`,
  });
  try {
    const errors = validateOverlayFile({ env: "staging", root: unpatched, exec: () => ({ error: { code: "ENOENT" } }) });
    assert.ok(errors.some((e) => e.includes("managed.invalid") && e.includes("postgres")));
  } finally {
    rmSync(unpatched, { recursive: true, force: true });
  }
});

test("rehearsal mode refuses production env, TARGET_ENDPOINT, ARGOCD_SERVER and VAULT_ADDR", () => {
  assert.equal(isProductionTarget("prod", ""), true);
  assert.equal(isProductionTarget("staging", "https://awap.example.com"), true);
  assert.equal(isProductionTarget("staging", "https://argocd.prod.awap.example"), true);
  assert.equal(isProductionTarget("staging", "https://staging.awap.local"), false);
  assert.ok(validatePrereqs({ env: "prod", mode: "rehearsal", envVars: ENV, overlayText: OVERLAY }).some((e) => e.startsWith("refusing to run rehearsal against production env")));
  const endpointErrors = validatePrereqs({ env: "staging", mode: "rehearsal", envVars: { ...ENV, TARGET_ENDPOINT: "https://awap.example.com" }, overlayText: OVERLAY });
  assert.ok(endpointErrors.some((e) => e.startsWith("refusing to run rehearsal against production TARGET_ENDPOINT")));
  const vaultErrors = validatePrereqs({ env: "staging", mode: "rehearsal", envVars: { ...ENV, VAULT_ADDR: "https://vault.prod.awap.example" }, overlayText: OVERLAY });
  assert.ok(vaultErrors.some((e) => e.startsWith("refusing to run rehearsal against production VAULT_ADDR")));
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
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("rollback evidence gate passes for repo and fails when missing", () => {
  assert.deepEqual(validateRollbackGateFromRoot(ROOT), []);
  const empty = makeFixture({});
  try {
    assert.ok(validateRollbackGateFromRoot(empty).some((e) => e.includes("rollback gate:")));
  } finally {
    rmSync(empty, { recursive: true, force: true });
  }
});

test("rehearsal evidence schema rejects self-attested sign-off, pending owners and release-time blockers", () => {
  assert.deepEqual(validateRehearsalEvidence(PENDING_REHEARSAL), []);
  assert.deepEqual(validateRehearsalEvidence({ ...PENDING_REHEARSAL, issue: 999 }), []);

  const selfAttested = validateRehearsalEvidence({
    ...PENDING_REHEARSAL,
    generatedBy: undefined,
    signOff: { status: "BLOCKED_ON_SECRETS", owner: "platform-sre", timestamp: "2026-12-22T01:59:02.729Z" },
    riskAcceptance: { required: true, status: "PENDING", owner: "platform-sre", reason: "no creds" },
  });
  assert.ok(selfAttested.some((e) => e.includes("must be generated by")));
  assert.ok(selfAttested.some((e) => e.includes("pending riskAcceptance must not assign an owner")));

  const releaseErrors = validateRehearsalEvidence(PENDING_REHEARSAL, { release: true });
  assert.ok(releaseErrors.some((e) => e.includes("liveCluster: true")));
  assert.ok(releaseErrors.some((e) => e.includes("signOff.status must be PASS")));

  const badFields = validateRehearsalEvidence({
    ...PENDING_REHEARSAL,
    issue: -1,
    environment: "prod",
    riskAcceptance: null,
    checks: [{ id: "x", status: "FAIL" }],
    rollbackEvidenceGate: "FAIL",
  });
  assert.ok(badFields.some((e) => e.includes("positive integer")));
  assert.ok(badFields.some((e) => e.includes("must be staging")));
  assert.ok(badFields.some((e) => e.includes("riskAcceptance")));
  assert.ok(badFields.some((e) => e.includes("check failed: x")));
  assert.ok(badFields.some((e) => e.includes("rollbackEvidenceGate")));
});

test("release mode gates the DoD and rehearsal without requiring digest pins", () => {
  const errors = [];
  const code = main(
    ["--mode", "check", "--env", "staging", "--release"],
    ENV,
    () => {},
    (line) => errors.push(line),
  );
  assert.equal(code, 1);
  const output = errors.join("\n");
  assert.match(output, /unchecked DoD item at release time/);
  assert.doesNotMatch(output, /must be pinned as/);
  assert.doesNotMatch(output, /must pin digest sha256/);
});

test("CLI enforces mode validation, prereq, rehearsal guard, --out evidence writing, release DoD gate and exit-2", () => {
  const silent = () => {};
  assert.equal(main(["--mode", "check"], {}, silent, silent), 0);
  assert.equal(main(["--mode", "unknown"], {}, silent, silent), 1);
  assert.equal(main(["--mode"], {}, silent, silent), 2);
  assert.equal(main(["--mode", "prereq", "--env", "staging"], {}, silent, silent), 1);
  assert.equal(main(["--mode", "rehearsal", "--env", "prod"], ENV, silent, silent), 1);
  assert.equal(main(["--mode", "check", "--release"], ENV, silent, silent), 1);
  assert.equal(main(["--plan", "docs/does-not-exist.md"], {}, silent, silent), 2);

  const dir = makeFixture({});
  const outRel = "evidence/rehearsal.json";
  try {
    assert.equal(main(["--mode", "rehearsal", "--env", "prod", "--out", join(dir, outRel)], ENV, silent, silent), 1);
    assert.equal(existsSync(join(dir, outRel)), false);

    assert.equal(
      main(["--mode", "rehearsal", "--env", "staging", "--out", join(dir, outRel)], {}, silent, silent),
      1,
    );
    const written = JSON.parse(readFileSync(join(dir, outRel), "utf8"));
    assert.equal(written.generatedBy, GENERATOR_ID);
    assert.equal(written.signOff.status, "PENDING");
    assert.equal(written.signOff.owner, null);
    assert.equal(written.riskAcceptance.status, "PENDING");
    assert.equal(written.riskAcceptance.owner, null);
    assert.deepEqual(validateRehearsalEvidence(written), []);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
