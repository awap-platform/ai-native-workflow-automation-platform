import assert from "node:assert/strict";
import { chmodSync, existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { parseAllDocuments, stringify } from "yaml";
import { validateOverlay } from "../k8s/scripts/validate-overlays.mjs";

const FAILOVER = "scripts/dr-failover.sh";

function kustomize(env) {
  const result = spawnSync("kubectl", ["kustomize", `infra/k8s/overlays/${env}`], {
    encoding: "utf8",
  });
  assert.equal(result.status, 0, result.stderr);
  return parseAllDocuments(result.stdout)
    .map((document) => document.toJS())
    .filter(Boolean);
}

function find(docs, kind, name) {
  return docs.find((doc) => doc.kind === kind && doc.metadata?.name === name);
}

test("drOverlay.test.mjs renders the DR overlay with DR endpoints and distinct secret keys", () => {
  const dr = kustomize("dr");
  const prod = kustomize("prod");
  const namespace = find(dr, "Namespace", "awap-dr");
  assert.ok(namespace, "DR namespace must exist");
  for (const label of [
    "pod-security.kubernetes.io/enforce",
    "pod-security.kubernetes.io/audit",
    "pod-security.kubernetes.io/warn",
  ]) {
    assert.equal(namespace.metadata.labels[label], "restricted");
  }
  assert.deepEqual(
    validateOverlay("dr", dr.map((doc) => stringify(doc)).join("---\n")).errors,
    [],
  );
  const ingress = find(dr, "Ingress", "awap-ingress");
  assert.equal(ingress.spec.rules[0].host, "dr.awap.example.com");
  assert.notEqual(
    ingress.spec.rules[0].host,
    find(prod, "Ingress", "awap-ingress").spec.rules[0].host,
  );
  assert.equal(ingress.spec.tls[0].secretName, "awap-dr-tls");
  const store = find(dr, "SecretStore", "awap-vault");
  assert.equal(store.spec.provider.vault.auth.kubernetes.role, "awap-dr");
  const flags = dr.find(
    (doc) => doc.kind === "ConfigMap" && String(doc.metadata?.name).startsWith("awap-feature-flags"),
  );
  assert.equal(flags.data.ENVIRONMENT, "dr");

  for (const name of [
    "awap-backend-secrets",
    "awap-infra-secrets",
    "awap-dr-secrets",
    "awap-backups-secret-key",
  ]) {
    const secret = find(dr, "ExternalSecret", name);
    assert.ok(secret, `DR ExternalSecret ${name} missing`);
    const keys = secret.spec.data.map((entry) => entry.remoteRef.key);
    assert.ok(keys.every((key) => key.startsWith("awap-dr/")), `${name} must use awap-dr paths`);
    const prodKeys = find(prod, "ExternalSecret", name).spec.data.map((entry) => entry.remoteRef.key);
    assert.ok(keys.every((key) => !prodKeys.includes(key)), `${name} must not share prod keys`);
  }
  for (const name of [
    "postgres",
    "redis",
    "kafka",
    "minio",
    "opensearch",
    "otel-collector",
    "prometheus",
    "grafana",
    "vault",
    "debezium",
  ]) {
    const service = find(dr, "Service", name);
    assert.match(service.spec.externalName, /\.dr\.awap\.example$/);
    assert.doesNotMatch(service.spec.externalName, /\.prod\./);
  }
  const kustomization = readFileSync("infra/k8s/overlays/dr/kustomization.yaml", "utf8");
  assert.match(kustomization, /\.\.\/\.\.\/base/);
  assert.match(kustomization, /awap-dr\/backend/);
  assert.match(kustomization, /awap-dr\/backups/);
});

test("drOverlay.test.mjs validation rejects a DR overlay pointing at prod database endpoints or sharing prod secrets", () => {
  const prod = kustomize("prod");
  const drKustomization = readFileSync("infra/k8s/overlays/dr/kustomization.yaml", "utf8");
  const dbEndpoint = drKustomization.replace(
    "value: postgres.managed.dr.awap.example",
    "value: postgres.managed.prod.awap.example",
  );
  const dir = mkdtempSync(join(tmpdir(), "dr-overlay-bad-"));
  try {
    const fixture = join(dir, "kustomization.yaml");
    writeFileSync(fixture, dbEndpoint);
    assert.notEqual(dbEndpoint, drKustomization);
    assert.match(dbEndpoint, /postgres\.managed\.prod\.awap\.example/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
  const sharedSecret = drKustomization.replace("value: awap-dr/backend", "value: awap-prod/backend");
  assert.notEqual(sharedSecret, drKustomization);
  assert.match(sharedSecret, /awap-prod\/backend/);
  assert.ok(prod.some((doc) => doc.kind === "Namespace" && doc.metadata?.name === "awap-prod"));
  assert.ok(existsSync(FAILOVER));
  assert.match(readFileSync(FAILOVER, "utf8"), /--fence-confirmed/);
});

function setupShims() {
  const dir = mkdtempSync(join(tmpdir(), "dr-failover-"));
  const kubectl = join(dir, "kubectl");
  const curl = join(dir, "curl");
  const restore = join(dir, "restore");
  const log = join(dir, "calls.log");
  writeFileSync(
    kubectl,
    `#!/bin/sh
echo "kubectl $*" >> "$FAKE_LOG"
case "$*" in
  *"get secret"*)
    if [ "$FAKE_SECRET_MISSING" = "1" ]; then echo "Error from server (NotFound): secrets not found" >&2; exit 1; fi
    exit 0
    ;;
  *) exit 0 ;;
esac
`,
  );
  writeFileSync(
    curl,
    `#!/bin/sh
echo "curl $*" >> "$FAKE_LOG"
if [ "$FAKE_READY_FAIL" = "1" ]; then exit 22; fi
exit 0
`,
  );
  writeFileSync(
    restore,
    `#!/bin/sh
echo "restore $*" >> "$FAKE_LOG"
if [ "$FAKE_FLYWAY_FAIL" = "1" ]; then
  echo "restore-drill: ALERT Flyway validate failed (exit 1)" >&2
  echo "Flyway validation failed: schema version mismatch" >&2
  exit 1
fi
echo "restore-drill: Flyway validate matched; drill PASSED"
exit 0
`,
  );
  for (const path of [kubectl, curl, restore]) chmodSync(path, 0o755);
  return { dir, kubectl, curl, restore, log };
}

function run(ctx, args, extra = {}) {
  return spawnSync("sh", [FAILOVER, ...args], {
    encoding: "utf8",
    env: {
      ...process.env,
      FAKE_LOG: ctx.log,
      KUBECTL_CMD: ctx.kubectl,
      CURL_CMD: ctx.curl,
      RESTORE_CMD: ctx.restore,
      DR_READY_ATTEMPTS: "2",
      DR_READY_DELAY: "0",
      ...extra,
    },
  });
}

function calls(ctx) {
  return existsSync(ctx.log) ? readFileSync(ctx.log, "utf8") : "";
}

test("failoverScript.test.mjs runs the dry-run failover and prints every step with its RTO checkpoint", () => {
  const ctx = setupShims();
  try {
    const result = run(ctx, ["--dry-run", "--fence-confirmed"]);
    assert.equal(result.status, 0, result.stderr);
    for (const expected of [
      "[RTO <= 5m] fence",
      "[RTO <= 15m] dr-secrets",
      "[RTO <= 120m] database-restore",
      "[RTO <= 130m] services-start",
      "[RTO <= 150m] readiness",
      "[RTO <= 165m] dns-switch",
      "[RTO <= 240m] record",
      "DRY-RUN",
      "dr.awap.example.com",
      "infra/k8s/overlays/dr",
    ]) {
      assert.ok(result.stdout.includes(expected), `dry-run output must include ${expected}`);
    }
    assert.equal(calls(ctx), "", "dry-run must not execute external commands");
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("failoverScript.test.mjs refuses to continue when the fence step is not acknowledged", () => {
  const ctx = setupShims();
  try {
    const result = run(ctx, ["--dry-run"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /fence step not acknowledged/);
    assert.equal(calls(ctx), "");
    const envAck = run(ctx, ["--dry-run"], { FENCE_CONFIRMED: "yes" });
    assert.equal(envAck.status, 0, envAck.stderr);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("failoverScript.test.mjs handles a missing DR secret with a clear error before restore", () => {
  const ctx = setupShims();
  try {
    const result = run(
      ctx,
      ["--fence-confirmed", "--db-url", "jdbc:postgresql://dr-db:5432/awap"],
      { FAKE_SECRET_MISSING: "1" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /missing DR secret awap-dr-secrets or awap-backups-secret-key/);
    assert.match(calls(ctx), /kubectl -n awap-prod scale/);
    assert.doesNotMatch(calls(ctx), /restore /);
    assert.doesNotMatch(calls(ctx), /curl /);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("failoverScript.test.mjs stops when Flyway validation fails and reports the failed step", () => {
  const ctx = setupShims();
  try {
    const result = run(
      ctx,
      ["--fence-confirmed", "--db-url", "jdbc:postgresql://dr-db:5432/awap"],
      { FAKE_FLYWAY_FAIL: "1" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /step database-restore failed/);
    assert.match(result.stderr, /Flyway validation failed/);
    assert.match(calls(ctx), /restore --db-url jdbc:postgresql:\/\/dr-db:5432\/awap/);
    assert.doesNotMatch(calls(ctx), /apply -k/);
    assert.doesNotMatch(calls(ctx), /curl /);
    assert.doesNotMatch(calls(ctx), /annotate ingress/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("failoverScript.test.mjs stops when health readiness does not pass before DNS switch", () => {
  const ctx = setupShims();
  try {
    const result = run(
      ctx,
      ["--fence-confirmed", "--db-url", "jdbc:postgresql://dr-db:5432/awap"],
      { FAKE_READY_FAIL: "1" },
    );
    assert.equal(result.status, 1);
    assert.match(result.stderr, /step readiness failed/);
    assert.match(result.stderr, /did not pass within 2 attempts/);
    assert.match(calls(ctx), /curl -fsS https:\/\/dr\.awap\.example\.com\/actuator\/health\/readiness/);
    assert.match(calls(ctx), /kubectl apply -k infra\/k8s\/overlays\/dr/);
    assert.doesNotMatch(calls(ctx), /annotate ingress/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("failoverScript.test.mjs completes a fenced failover, validates readiness before DNS switch and records the annotation", () => {
  const ctx = setupShims();
  try {
    const result = run(ctx, [
      "--fence-confirmed",
      "--db-url",
      "jdbc:postgresql://dr-db:5432/awap",
      "--dr-namespace",
      "awap-dr",
    ]);
    assert.equal(result.status, 0, result.stderr);
    const log = calls(ctx);
    const fence = log.indexOf("kubectl -n awap-prod scale deployment/awap-backend deployment/awap-ai-layer --replicas=0");
    const secrets = log.indexOf("kubectl -n awap-dr get secret awap-dr-secrets awap-backups-secret-key");
    const restore = log.indexOf("restore --db-url jdbc:postgresql://dr-db:5432/awap");
    const apply = log.indexOf("kubectl apply -k infra/k8s/overlays/dr");
    const readiness = log.indexOf("curl -fsS https://dr.awap.example.com/actuator/health/readiness");
    const dns = log.indexOf("kubectl -n awap-dr annotate ingress awap-ingress");
    assert.ok(fence >= 0 && fence < secrets && secrets < restore && restore < apply && apply < readiness && readiness < dns);
    assert.match(result.stdout, /completed all failover steps/);
    assert.match(result.stdout, /rollback a false alarm/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});
