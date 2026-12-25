import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { parse, parseAllDocuments } from "yaml";

const CRONJOB = "infra/k8s/base/pg-backup-cronjob.yaml";
const SECRETS = "infra/k8s/base/external-secrets.yaml";
const OVERLAYS = ["dev", "staging", "prod"];

function parseAll(text) {
  return parseAllDocuments(text)
    .map((document) => document.toJS())
    .filter(Boolean);
}

function cronJob(text = readFileSync(CRONJOB, "utf8")) {
  return parse(text);
}

function podSpec(job) {
  return job.spec.jobTemplate.spec.template.spec;
}

function containerByName(pod, name) {
  return (pod.containers ?? []).find((container) => container.name === name);
}

function initContainerByName(pod, name) {
  return (pod.initContainers ?? []).find((container) => container.name === name);
}

function scriptOf(container) {
  const command = container?.command ?? [];
  return command[command.length - 1] ?? "";
}

export function validateBackupCronJob(job, secrets, overlayTexts = {}) {
  const errors = [];
  const pod = podSpec(job);
  const dump = initContainerByName(pod, "pgdump");
  const upload = containerByName(pod, "upload");
  if (!dump) errors.push("pgdump init container is missing");
  if (!upload) errors.push("upload container is missing");
  if (!dump || !upload) return errors;

  const dumpScript = scriptOf(dump);
  const uploadScript = scriptOf(upload);
  const encryptionEnv = (dump.env ?? []).find((entry) => entry.name === "BACKUP_ENCRYPTION_KEY");
  if (encryptionEnv?.valueFrom?.secretKeyRef?.name !== "awap-backups-secret-key") {
    errors.push("BACKUP_ENCRYPTION_KEY must reference secret awap-backups-secret-key");
  }
  if (encryptionEnv?.valueFrom?.secretKeyRef?.key !== "encryption-key") {
    errors.push("BACKUP_ENCRYPTION_KEY must reference key encryption-key");
  }
  if (encryptionEnv && "value" in encryptionEnv) {
    errors.push("BACKUP_ENCRYPTION_KEY must not contain a literal key value");
  }
  const gpgIndex = dumpScript.search(/(?:^|\s)gpg\s[\s\S]*--symmetric/);
  const dumpIndex = dumpScript.indexOf("pg_dump ");
  if (dumpIndex < 0) errors.push("pg_dump command is missing");
  if (gpgIndex < 0) errors.push("GPG encryption command is missing");
  if (dumpIndex >= 0 && gpgIndex >= 0 && gpgIndex < dumpIndex) {
    errors.push("GPG encryption must run after pg_dump");
  }
  if (!/rm -f "\$PLAINTEXT"/.test(dumpScript)) {
    errors.push("plaintext dump must be removed after encryption");
  }
  if (!/sha256sum/.test(dumpScript)) {
    errors.push("encrypted artifact checksum must be written");
  }
  if (!dumpScript.includes(".dump.gz") || !/\.gpg/.test(dumpScript)) {
    errors.push("encrypted artifacts must use the .dump.gz.gpg suffix");
  }
  const sseIndex = uploadScript.indexOf("mc encrypt set SSE-S3");
  const firstCopy = uploadScript.indexOf("mc cp ");
  if (sseIndex < 0) errors.push("upload must configure MinIO SSE-S3");
  if (sseIndex >= 0 && firstCopy >= 0 && sseIndex > firstCopy) {
    errors.push("MinIO SSE-S3 must be configured before upload");
  }
  if (uploadScript.includes("|| true")) {
    errors.push("upload failures must not be swallowed with || true");
  }
  if (!/\*\.dump\.gz\.gpg/.test(uploadScript)) {
    errors.push("upload must only copy encrypted .dump.gz.gpg artifacts");
  }
  if (!uploadScript.includes("ALERT encrypted backup artifact is empty")) {
    errors.push("upload must refuse an empty encrypted artifact");
  }
  if (uploadScript.includes("*.dump.gz\"") && !uploadScript.includes("*.dump.gz.gpg")) {
    errors.push("upload must not copy plaintext dumps");
  }
  if (/gpg[\s\S]*--symmetric/.test(uploadScript)) {
    errors.push("encryption must run before upload");
  }

  const secretDocs = parseAll(secrets);
  const backupSecret = secretDocs.find(
    (doc) => doc?.kind === "ExternalSecret" && doc.metadata?.name === "awap-backups-secret-key",
  );
  if (!backupSecret) {
    errors.push("ExternalSecret awap-backups-secret-key is missing");
  } else {
    const entry = backupSecret.spec?.data?.find((item) => item.secretKey === "encryption-key");
    if (!entry?.remoteRef?.key || !String(entry.remoteRef.key).endsWith("/backups")) {
      errors.push("awap-backups-secret-key must read the encryption-key from a backups Vault path");
    }
    if (entry?.remoteRef?.property !== "encryption-key") {
      errors.push("awap-backups-secret-key must map the encryption-key property");
    }
  }
  for (const env of OVERLAYS) {
    const text = overlayTexts[env] ?? readFileSync(`infra/k8s/overlays/${env}/kustomization.yaml`, "utf8");
    if (!text.includes("name: awap-backups-secret-key") || !text.includes(`awap-${env}/backups`)) {
      errors.push(`${env} overlay must map awap-backups-secret-key to awap-${env}/backups`);
    }
  }
  if (JSON.stringify(job).match(/encryption-key.{0,10}value:/)) {
    errors.push("encryption key literal must not appear in the CronJob manifest");
  }
  return errors;
}

test("pgBackupManifest.test.mjs asserts the CronJob encrypts before upload and sources the key from the secret store", () => {
  const job = cronJob();
  assert.equal(job.spec.schedule, "0 1 * * *");
  assert.equal(job.spec.concurrencyPolicy, "Forbid");
  assert.deepEqual(
    validateBackupCronJob(job, readFileSync(SECRETS, "utf8")),
    [],
  );
});

test("pgBackupManifest.test.mjs asserts the CronJob runs the encryption command before upload and leaves no plaintext", () => {
  const job = cronJob();
  const pod = podSpec(job);
  assert.ok(initContainerByName(pod, "pgdump"), "pgdump must be an init container so it completes first");
  const dumpScript = scriptOf(initContainerByName(pod, "pgdump"));
  assert.match(dumpScript, /pg_dump[\s\S]*--format=custom/);
  assert.match(dumpScript, /gpg[\s\S]*--symmetric[\s\S]*--cipher-algo AES256/);
  assert.match(dumpScript, /rm -f "\$PLAINTEXT"/);
  assert.match(dumpScript, /sha256sum/);
  const uploadScript = scriptOf(containerByName(pod, "upload"));
  assert.ok(uploadScript.indexOf("mc encrypt set SSE-S3") < uploadScript.indexOf("mc cp "));
  assert.match(uploadScript, /\*\.dump\.gz\.gpg/);
  assert.match(uploadScript, /sha256sum -c/);
  assert.doesNotMatch(uploadScript, /\.dump\.gz"\s/);
});

test("pgBackupManifest.test.mjs fails when the encryption step is removed, moved after upload, or the secretKeyRef is dropped", () => {
  const secrets = readFileSync(SECRETS, "utf8");
  const removed = cronJob();
  const removedDump = initContainerByName(podSpec(removed), "pgdump");
  removedDump.command[removedDump.command.length - 1] = scriptOf(removedDump).replace(
    /printf '%s' "\$BACKUP_ENCRYPTION_KEY" \| gpg[\s\S]*?"\$PLAINTEXT" >\/dev\/null 2>&1/,
    ": skipped encryption",
  );
  assert.ok(
    validateBackupCronJob(removed, secrets).some((error) => error.includes("GPG encryption command is missing")),
  );

  const moved = cronJob();
  const movedPod = podSpec(moved);
  const movedUpload = containerByName(movedPod, "upload");
  movedUpload.command[movedUpload.command.length - 1] +=
    "\nprintf '%s' \"$BACKUP_ENCRYPTION_KEY\" | gpg --batch --yes --symmetric --cipher-algo AES256 --output /backup/x.gpg /backup/x\n";
  assert.ok(
    validateBackupCronJob(moved, secrets).some((error) => error.includes("encryption must run before upload")),
  );

  const noRef = cronJob();
  const env = initContainerByName(podSpec(noRef), "pgdump").env.find(
    (entry) => entry.name === "BACKUP_ENCRYPTION_KEY",
  );
  env.valueFrom = { configMapKeyRef: { name: "other", key: "k" } };
  assert.ok(
    validateBackupCronJob(noRef, secrets).some((error) => error.includes("secretKeyRef") || error.includes("awap-backups-secret-key")),
  );
});

test("pgBackupManifest.test.mjs rejects swallowed failures, empty artifacts and literal keys", () => {
  const job = cronJob();
  const upload = containerByName(podSpec(job), "upload");
  upload.command[upload.command.length - 1] = `${scriptOf(upload)} || true`;
  const secrets = readFileSync(SECRETS, "utf8");
  assert.ok(validateBackupCronJob(job, secrets).some((error) => error.includes("|| true")));

  const literal = cronJob();
  const env = initContainerByName(podSpec(literal), "pgdump").env.find(
    (entry) => entry.name === "BACKUP_ENCRYPTION_KEY",
  );
  env.valueFrom = undefined;
  env.value = "not-a-real-key";
  assert.ok(
    validateBackupCronJob(literal, secrets).some((error) => error.includes("literal key value")),
  );
});

test("pgBackupManifest.test.mjs asserts every backup key is declared once and uses its own Vault path", () => {
  const secretDocs = parseAll(readFileSync(SECRETS, "utf8"));
  const backupSecret = secretDocs.find(
    (doc) => doc.kind === "ExternalSecret" && doc.metadata?.name === "awap-backups-secret-key",
  );
  assert.ok(backupSecret);
  assert.equal(backupSecret.spec.data.length, 1);
  assert.equal(backupSecret.spec.data[0].secretKey, "encryption-key");
  for (const env of OVERLAYS) {
    const text = readFileSync(`infra/k8s/overlays/${env}/kustomization.yaml`, "utf8");
    assert.match(text, new RegExp(`awap-${env}/backups`));
  }
});
