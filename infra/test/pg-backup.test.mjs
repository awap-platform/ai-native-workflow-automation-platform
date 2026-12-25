import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { parse } from "yaml";

const MANIFEST = "infra/k8s/base/pg-backup-cronjob.yaml";

function job() {
  return parse(readFileSync(MANIFEST, "utf8"));
}

function podSpec(manifest = job()) {
  return manifest.spec.jobTemplate.spec.template.spec;
}

function scriptOf(container) {
  return container.command[container.command.length - 1];
}

function validate(manifest) {
  const errors = [];
  const pod = podSpec(manifest);
  const provision = pod.initContainers?.find((container) => container.name === "provision-bucket");
  const dump = pod.initContainers?.find((container) => container.name === "pgdump");
  const upload = pod.containers?.find((container) => container.name === "upload");
  if (!provision) errors.push("provision-bucket init container is missing");
  if (!dump) errors.push("pgdump init container is missing");
  if (!upload) errors.push("upload container is missing");
  if (!provision || !dump || !upload) return errors;
  const provisionScript = scriptOf(provision);
  const dumpScript = scriptOf(dump);
  const uploadScript = scriptOf(upload);
  if (manifest.spec.schedule !== "0 1 * * *") errors.push("backup schedule must be daily at 01:00 UTC");
  if (manifest.spec.concurrencyPolicy !== "Forbid") errors.push("backup concurrencyPolicy must be Forbid");
  if (!/--format=custom/.test(dumpScript) || !/--compress=9/.test(dumpScript)) {
    errors.push("pg_dump must use custom compression");
  }
  if (!/(?:^|\s)gpg\s[\s\S]*--symmetric[\s\S]*AES256/.test(dumpScript)) {
    errors.push("GPG encryption step is missing");
  }
  const keyEnv = (dump.env ?? []).find((entry) => entry.name === "BACKUP_ENCRYPTION_KEY");
  if (
    keyEnv?.valueFrom?.secretKeyRef?.name !== "awap-backups-secret-key" ||
    keyEnv?.valueFrom?.secretKeyRef?.key !== "encryption-key"
  ) {
    errors.push("backup encryption secret reference is missing");
  }
  if (!/mc encrypt set SSE-S3/.test(uploadScript)) errors.push("SSE-S3 configuration is missing");
  if (!/\*\.dump\.gz\.gpg/.test(uploadScript)) errors.push("upload must only copy encrypted artifacts");
  if (!/sha256sum -c/.test(uploadScript)) errors.push("upload must verify the checksum");
  if (!/mc mb --with-lock/.test(provisionScript)) errors.push("bucket must be created with object lock");
  if (!/mc version enable/.test(provisionScript)) errors.push("bucket versioning step is missing");
  if (!/mc retention set --default governance 90d/.test(provisionScript)) {
    errors.push("90 day retention command is missing");
  }
  if (/\|\|\s*true/.test(provisionScript + uploadScript)) {
    errors.push("backup failures must not be swallowed with || true");
  }
  if (uploadScript.includes("mc mb --ignore-existing")) {
    errors.push("bucket creation must stay in the provisioning step");
  }
  return errors;
}

test("pg-backup.test.mjs asserts schedule, compression, encryption, upload and retention in the CronJob", () => {
  const manifest = job();
  assert.equal(manifest.spec.schedule, "0 1 * * *");
  assert.deepEqual(validate(manifest), []);
  const pod = podSpec(manifest);
  assert.ok(pod.initContainers.some((container) => container.name === "provision-bucket"));
  const upload = pod.containers.find((container) => container.name === "upload");
  assert.ok(scriptOf(upload).indexOf("mc encrypt set SSE-S3") < scriptOf(upload).indexOf("mc cp "));
});

test("pg-backup.test.mjs fails when the encryption step, secret reference or retention is removed", () => {
  const withoutEncryption = job();
  const dump = podSpec(withoutEncryption).initContainers.find((container) => container.name === "pgdump");
  dump.command[dump.command.length - 1] = scriptOf(dump).replace(/gpg --batch/g, "true");
  assert.match(validate(withoutEncryption).join("\n"), /GPG encryption step is missing/);

  const withoutSecret = job();
  const dumpNoSecret = podSpec(withoutSecret).initContainers.find((container) => container.name === "pgdump");
  dumpNoSecret.env = dumpNoSecret.env.filter((entry) => entry.name !== "BACKUP_ENCRYPTION_KEY");
  assert.match(validate(withoutSecret).join("\n"), /encryption secret reference is missing/);

  const withoutRetention = job();
  const provision = podSpec(withoutRetention).initContainers.find(
    (container) => container.name === "provision-bucket",
  );
  provision.command[provision.command.length - 1] = scriptOf(provision).replace(
    "mc retention set --default governance 90d",
    "true",
  );
  assert.match(validate(withoutRetention).join("\n"), /90 day retention command is missing/);

  const swallowed = job();
  const upload = podSpec(swallowed).containers.find((container) => container.name === "upload");
  upload.command[upload.command.length - 1] = `${scriptOf(upload)} || true`;
  assert.match(validate(swallowed).join("\n"), /\|\| true/);
});
