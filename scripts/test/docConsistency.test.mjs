// Phase 3 documentation consistency tests (issue #665): RPO targets, rollback drill evidence,
// implementation-backed claims, compliance inventory evidence/gaps and SSO copy parity.
import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { dirname, resolve } from "node:path";
import test from "node:test";

import {
  PHASE3_DOCS,
  checkComplianceInventory,
  checkImplementationClaims,
  checkRollbackDrillConsistency,
  checkRpoConsistency,
  checkSsoMessages,
  extractRpoTargets,
} from "../lib/doc-consistency.mjs";

const ROOT = resolve(import.meta.dirname, "../..");
const read = (relative) => readFileSync(resolve(ROOT, relative), "utf8");
const docs = Object.fromEntries(PHASE3_DOCS.map((file) => [file, read(file)]));
const evidence = JSON.parse(read("docs/release/evidence/canary-drill.json"));
const configs = {
  pgBackup: read("infra/k8s/base/pg-backup-cronjob.yaml"),
  postgres: read("infra/k8s/platform/dev/postgres.yaml"),
  minioReplication: read("infra/k8s/base/minio-replication-cronjob.yaml"),
  alertRules: read("infra/prometheus/alert-rules.yml"),
  drOverlay: read("infra/k8s/overlays/dr/kustomization.yaml"),
};

test("docConsistency.test.mjs passes when all Phase 3 docs use the same 15 minute RPO target", () => {
  const targets = PHASE3_DOCS.flatMap((file) => extractRpoTargets(docs[file]));
  assert.ok(targets.length >= 3, `expected explicit RPO targets, got ${targets.length}`);
  assert.ok(targets.every((target) => Math.abs(target.minutes - 15) < 0.001));
  assert.deepEqual(checkRpoConsistency(docs), []);
  const script = read("scripts/restore-drill.sh");
  assert.match(script, /RPO<=15min/);
  assert.doesNotMatch(script, /RPO\s*<=\s*24h/i);
});

test("docConsistency.test.mjs fails when two runbooks disagree on the RPO value", () => {
  const contradictory = checkRpoConsistency({
    "docs/operations-runbook.md": `${docs["docs/operations-runbook.md"]}\nThe target is RPO ≤ 24h / RTO ≤ 4h.\n`,
    "docs/dr-runbook.md": docs["docs/dr-runbook.md"],
  });
  assert.match(contradictory.join("\n"), /contradictory RPO target \(1440 minutes\)/);
  const absent = checkRpoConsistency({ "docs/operations-runbook.md": "no target described" });
  assert.match(absent.join("\n"), /no explicit RPO target/);
  const hours = checkRpoConsistency({ "docs/dr-runbook.md": "RPO <= 900 seconds" });
  assert.deepEqual(hours, []);
});

test("docConsistency.test.mjs reconciles rollback drill status with the evidence file", () => {
  assert.deepEqual(
    checkRollbackDrillConsistency({
      operationsText: docs["docs/operations-runbook.md"],
      releaseText: docs["docs/release-runbook.md"],
      phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
      evidence,
    }),
    [],
  );
  const staleOps = checkRollbackDrillConsistency({
    operationsText: `${docs["docs/operations-runbook.md"]}\n> Status: no live canary or rollback drill has been executed for this change.`,
    releaseText: docs["docs/release-runbook.md"],
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence,
  });
  assert.match(staleOps.join("\n"), /operations runbook still claims the rollback drill was not executed/);
  const stalePhase10 = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"],
    phase10Text: `${docs["docs/ui-ux/phase-10-release-readiness.md"]}\n- The canary was not executed: no traffic was shifted.`,
    evidence,
  });
  assert.match(stalePhase10.join("\n"), /phase 10 readiness still claims the canary was not executed/);
  const wrongNumbers = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"].replace("Detection took 37 ms", "Detection took 43 ms"),
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence,
  });
  assert.match(wrongNumbers.join("\n"), /detection time does not match evidence \(37 ms\)/);
  const wrongDate = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"].replaceAll("2026-11-24", "2026-11-25"),
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence,
  });
  assert.match(wrongDate.join("\n"), /does not record the executed rollback drill date 2026-11-24/);
  const missingEvidence = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"],
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence: { ...evidence, executedAt: undefined },
  });
  assert.match(missingEvidence.join("\n"), /missing executedAt/);
  const missingRollback = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"],
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence: { ...evidence, rollback: undefined },
  });
  assert.match(missingRollback.join("\n"), /missing the rollback section/);
  const wrongRestore = checkRollbackDrillConsistency({
    operationsText: docs["docs/operations-runbook.md"],
    releaseText: docs["docs/release-runbook.md"].replace("restore completed at 54 ms", "restore completed at 62 ms"),
    phase10Text: docs["docs/ui-ux/phase-10-release-readiness.md"],
    evidence,
  });
  assert.match(wrongRestore.join("\n"), /restore time does not match evidence \(54 ms\)/);
});

test("docConsistency.test.mjs fails when a runbook claims behaviour without the implementing configuration", () => {
  assert.deepEqual(checkImplementationClaims({ documents: docs, configs }), []);
  const claims = [
    ["backup encryption", "Backup encryption uses GPG AES-256.", "pgBackup"],
    ["WAL archiving", "WAL archiving is enabled.", "postgres"],
    ["bucket versioning", "Bucket versioning protects history.", "pgBackup"],
    ["replication monitoring", "Replication monitoring uses awap_replication_ metrics.", "minioReplication"],
    ["DR overlay", "The DR overlay is deployed.", "drOverlay"],
  ];
  for (const [name, docText, key] of claims) {
    const violations = checkImplementationClaims({
      documents: { "docs/fixture.md": docText },
      configs: { ...configs, [key]: "" },
    });
    assert.match(violations.join("\n"), new RegExp(`docs claim ${name} without the implementing configuration`));
    assert.deepEqual(
      checkImplementationClaims({ documents: { "docs/fixture.md": docText }, configs }),
      [],
    );
  }
});

test("docConsistency.test.mjs confirms all compliance inventory evidence links resolve", () => {
  const inventoryText = read("docs/compliance-inventory.md");
  const resolvePath = (link) =>
    existsSync(resolve(ROOT, "docs", link.replace(/[?#].*$/, "")));
  assert.deepEqual(checkComplianceInventory({ inventoryText, resolvePath }), []);
});

test("docConsistency.test.mjs fails when a compliance gap row has no open issue link or an evidence link is dead", () => {
  const inventoryText = read("docs/compliance-inventory.md");
  const resolvePath = (link) =>
    existsSync(resolve(ROOT, "docs", link.replace(/[?#].*$/, "")));
  const missingGapIssue = inventoryText.replace("| None |", "| Open SSO provider gap |");
  assert.match(
    checkComplianceInventory({ inventoryText: missingGapIssue, resolvePath }).join("\n"),
    /open gap must link an issue/,
  );
  const linkedGap = inventoryText.replace("| None |", "| [tracked #999](https://github.com/awap-platform/ai-native-workflow-automation-platform/issues/999) |");
  assert.deepEqual(checkComplianceInventory({ inventoryText: linkedGap, resolvePath }), []);
  const deadEvidence = inventoryText.replace(
    "SsoLoginServiceTest.java`](../backend/identity/src/test/java/com/awap/identity/application/SsoLoginServiceTest.java)",
    "SsoLoginServiceTest.java`](../backend/identity/src/test/java/com/awap/identity/application/Missing.java)",
  );
  assert.match(
    checkComplianceInventory({ inventoryText: deadEvidence, resolvePath }).join("\n"),
    /evidence link does not resolve/,
  );
  const plainEvidence = inventoryText.replace(
    "| [`SsoLoginServiceTest.java`](../backend/identity/src/test/java/com/awap/identity/application/SsoLoginServiceTest.java), [`OidcIdTokenVerifierTest.java`](../backend/identity/src/test/java/com/awap/identity/infrastructure/OidcIdTokenVerifierTest.java), [`SamlAssertionValidatorTest.java`](../backend/identity/src/test/java/com/awap/identity/infrastructure/SamlAssertionValidatorTest.java), [`LoginCard.sso.test.tsx`](../frontend/components/auth/__tests__/LoginCard.sso.test.tsx) |",
    "| Sso tests |",
  );
  assert.match(
    checkComplianceInventory({ inventoryText: plainEvidence, resolvePath }).join("\n"),
    /evidence must link a real repository file/,
  );
  const missingSection = checkComplianceInventory({ inventoryText: "# no table", resolvePath });
  assert.match(missingSection.join("\n"), /missing the Phase 3 enterprise controls section/);
  const deadLink = checkComplianceInventory({
    inventoryText: `${inventoryText}\n[broken](missing-file.md)\n`,
    resolvePath,
  });
  assert.match(deadLink.join("\n"), /evidence link is dead: missing-file.md/);
  const noRows = checkComplianceInventory({
    inventoryText:
      "## Phase 3 enterprise controls\n\n| Control | A | B | C | D | E |\n|---|---|---|---|---|---|\n",
    resolvePath,
  });
  assert.match(noRows.join("\n"), /no control rows/);
});

test("docConsistency.test.mjs confirms the frontend SSO message matches the enabled capability", () => {
  const en = JSON.parse(read("frontend/messages/en.json"));
  const tr = JSON.parse(read("frontend/messages/tr.json"));
  const uiSource = read("frontend/components/auth/SsoProviderSection.tsx");
  const backendSource = read("frontend/components/auth/SsoProviderSection.tsx");
  assert.deepEqual(checkSsoMessages({ en, tr, uiSource, backendSource }), []);
  assert.match(en["auth.ssoEmpty"], /provider is configured/i);
  assert.match(tr["auth.ssoEmpty"], /sağlayıcı/i);
  assert.equal(
    /\b(auth\.ssoSection|auth\.ssoContinue|auth\.ssoLoading|auth\.ssoError|auth\.ssoRetry)\b/.test(
      JSON.stringify(en),
    ),
    /\b(auth\.ssoSection|auth\.ssoContinue|auth\.ssoLoading|auth\.ssoError|auth\.ssoRetry)\b/.test(
      JSON.stringify(tr),
    ),
  );
});

test("docConsistency.test.mjs fails when en and tr SSO messages disagree on capability", () => {
  const en = JSON.parse(read("frontend/messages/en.json"));
  const tr = JSON.parse(read("frontend/messages/tr.json"));
  const uiSource = read("frontend/components/auth/SsoProviderSection.tsx");
  const staleEn = { ...en, "auth.ssoEmpty": "Single sign-on is not available for this workspace." };
  assert.match(
    checkSsoMessages({ en: staleEn, tr, uiSource, backendSource: uiSource }).join("\n"),
    /en auth\.ssoEmpty still claims SSO is not available/,
  );
  const staleTr = { ...tr, "auth.ssoEmpty": "Bu çalışma alanı için tek oturum açma kullanılamıyor." };
  assert.match(
    checkSsoMessages({ en, tr: staleTr, uiSource, backendSource: uiSource }).join("\n"),
    /tr auth\.ssoEmpty still claims SSO is not available/,
  );
  const disagreeEn = { ...en, "auth.ssoEmpty": "Single sign-on is enabled when an administrator configures a provider." };
  const disagreeTr = { ...tr, "auth.ssoEmpty": "Bu çalışma alanında tek oturum açma kullanılamıyor." };
  assert.match(
    checkSsoMessages({ en: disagreeEn, tr: disagreeTr, uiSource, backendSource: uiSource }).join("\n"),
    /disagree on the enabled capability|still claims/,
  );
  const noProviderWord = { ...en, "auth.ssoEmpty": "Use your email and password instead." };
  assert.match(
    checkSsoMessages({ en: noProviderWord, tr, uiSource, backendSource: uiSource }).join("\n"),
    /must describe provider configuration|disagree/,
  );
  const missingKey = checkSsoMessages({
    en: { ...en, "auth.ssoEmpty": undefined },
    tr,
    uiSource,
    backendSource: uiSource,
  });
  assert.match(missingKey.join("\n"), /en locale is missing auth\.ssoEmpty/);
  const missingUi = checkSsoMessages({ en, tr, uiSource: "", backendSource: uiSource });
  assert.match(missingUi.join("\n"), /no longer renders auth\.ssoEmpty/);
  const missingCapability = checkSsoMessages({ en, tr, uiSource, backendSource: "" });
  assert.match(missingCapability.join("\n"), /SSO capability source cannot be confirmed/);
});
