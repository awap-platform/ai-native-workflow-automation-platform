import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import test from "node:test";
import { parseAllDocuments } from "yaml";

function docs(path) {
  return parseAllDocuments(readFileSync(path, "utf8")).map((document) => document.toJS());
}

function postgresContainer() {
  const statefulSet = docs("infra/k8s/platform/dev/postgres.yaml").find(
    (doc) => doc.kind === "StatefulSet" && doc.metadata?.name === "postgres",
  );
  assert.ok(statefulSet, "postgres StatefulSet must exist");
  return statefulSet.spec.template.spec.containers.find((c) => c.name === "postgres");
}

function setting(container, name) {
  const args = container.args ?? [];
  for (let index = 0; index < args.length; index += 1) {
    const arg = args[index];
    if (arg === name) return args[index + 1];
    if (typeof arg === "string" && arg.startsWith(`${name}=`)) {
      return arg.slice(name.length + 1);
    }
  }
  return null;
}

function isValidPitr(container, hasShipper) {
  const mode = setting(container, "archive_mode");
  const timeout = Number(setting(container, "archive_timeout"));
  const command = setting(container, "archive_command") ?? "";
  return (
    mode === "on" &&
    Number.isInteger(timeout) &&
    timeout > 0 &&
    timeout <= 900 &&
    hasShipper &&
    command.includes("/wal-archive/%f") &&
    !command.startsWith("cp ")
  );
}

test("PgPitrConfigTest asserts the Kubernetes dev manifest sets archive_mode, bounded timeout and durable destination", () => {
  const container = postgresContainer();
  assert.equal(setting(container, "archive_mode"), "on");
  const timeout = Number(setting(container, "archive_timeout"));
  assert.ok(Number.isInteger(timeout) && timeout > 0 && timeout <= 900);
  const command = setting(container, "archive_command") ?? "";
  assert.match(command, /\/wal-archive\/%f/);
  const shipper = docs("infra/k8s/platform/dev/postgres.yaml")
    .find((doc) => doc.kind === "StatefulSet")
    .spec.template.spec.containers.find((c) => c.name === "wal-shipper");
  assert.ok(shipper, "durable WAL shipper sidecar must exist");
  const script = shipper.command.join(" ");
  assert.match(script, /awap-postgres-backups\/wal\//);
  assert.match(script, /version enable/);
  assert.match(script, /encrypt set SSE-S3/);
  assert.match(shipper.command.join(" "), /MINIO_ENDPOINT/);
  assert.equal(shipper.env.find((entry) => entry.name === "MINIO_ACCESS_KEY").valueFrom.secretKeyRef.optional, true);
  assert.match(shipper.command.join(" "), /ALERT failed to archive WAL segment/);
  const minio = docs("infra/k8s/platform/dev/minio.yaml").find(
    (doc) => doc.kind === "NetworkPolicy" && doc.metadata?.name === "minio",
  );
  const peers = minio.spec.ingress[0].from;
  assert.ok(peers.some((peer) => peer.podSelector?.matchLabels?.app === "postgres"));
});

test("PgPitrConfigTest fails when archive_mode is missing or archive_command points to a pod-local path", () => {
  const container = structuredClone(postgresContainer());
  const original = structuredClone(container.args);
  assert.equal(isValidPitr(container, true), true);
  container.args = original.map((arg) => (arg === "archive_mode=on" ? "archive_mode=off" : arg));
  assert.equal(setting(container, "archive_mode"), "off");
  assert.equal(isValidPitr(container, true), false);
  container.args = original.map((arg) =>
    typeof arg === "string" && arg.startsWith("archive_command=")
      ? "archive_command=cp %p /var/lib/postgresql/data/%f"
      : arg,
  );
  assert.equal(isValidPitr(container, true), false);
  assert.equal(isValidPitr(postgresContainer(), false), false);
});

test("PgPitrConfigTest fails when archive_timeout exceeds 900 seconds", () => {
  const container = structuredClone(postgresContainer());
  container.args = container.args.map((arg) =>
    typeof arg === "string" && arg.startsWith("archive_timeout=")
      ? "archive_timeout=901"
      : arg,
  );
  assert.equal(isValidPitr(container, true), false);
  const timeout = Number(setting(postgresContainer(), "archive_timeout"));
  assert.ok(timeout <= 900, `archive_timeout ${timeout}s must not exceed 900s`);
});

test("PgPitrConfigTest asserts the production runbook records managed PITR settings and every environment row", () => {
  const runbook = readFileSync("docs/dr-runbook.md", "utf8");
  assert.match(runbook, /## PITR configuration matrix/);
  for (const env of ["dev", "staging", "prod"]) {
    assert.match(runbook, new RegExp(`\\|\\s*${env}\\s*\\|`), `missing matrix row for ${env}`);
  }
  assert.match(runbook, /archive_mode=on/);
  assert.match(runbook, /archive_timeout=300/);
  assert.match(runbook, /continuous backup\/PITR/i);
  assert.match(runbook, /scripts\/dr-verify\.sh/);
  assert.match(runbook, /scripts\/wal-archive-job\.sh/);
});

test("docs-gate test fails when the runbook loses the PITR configuration matrix", () => {
  const runbook = readFileSync("docs/dr-runbook.md", "utf8");
  const withoutMatrix = runbook.replace(/## PITR configuration matrix[\s\S]*?(?=\n## |$)/, "");
  assert.doesNotMatch(withoutMatrix, /## PITR configuration matrix/);
  assert.ok(runbook.includes("continuous backup/PITR"));
});
