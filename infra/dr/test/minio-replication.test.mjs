import assert from "node:assert/strict";
import { mkdirSync, writeFileSync } from "node:fs";
import test from "node:test";
import {
  cleanupContainers,
  cleanupNetwork,
  docker,
  integrationEnabled,
  sleepSync,
  uniqueName,
  waitUntil,
} from "./helpers.mjs";

function validateReplicaSnapshot(snapshot) {
  const errors = [];
  if (!snapshot.sourceObjects.includes("key")) {
    errors.push("source object key is missing");
  }
  if (!snapshot.targetObjects.includes("key")) {
    errors.push("target is missing object key");
  }
  if (!snapshot.targetContent.includes("v3")) {
    errors.push("target content does not match the latest source object");
  }
  if ((snapshot.targetVersions ?? 0) < 2) {
    errors.push("target is missing a prior version after overwrite");
  }
  if (snapshot.lagSeconds > 900) {
    errors.push(`measured replication lag ${snapshot.lagSeconds}s exceeds 900s`);
  }
  if (errors.length > 0) {
    throw new Error(errors.join("; "));
  }
  return true;
}

test("MinioReplicationIT fails when the target is missing an object or a prior version", () => {
  assert.equal(
    validateReplicaSnapshot({
      sourceObjects: ["key"],
      targetObjects: ["key"],
      targetContent: "v3",
      targetVersions: 2,
      lagSeconds: 5,
    }),
    true,
  );
  assert.throws(
    () =>
      validateReplicaSnapshot({
        sourceObjects: ["key"],
        targetObjects: [],
        targetContent: "",
        targetVersions: 0,
        lagSeconds: 5,
      }),
    /missing object key|prior version/,
  );
  assert.throws(
    () =>
      validateReplicaSnapshot({
        sourceObjects: ["key"],
        targetObjects: ["key"],
        targetContent: "v3",
        targetVersions: 1,
        lagSeconds: 5,
      }),
    /missing a prior version/,
  );
  assert.throws(
    () =>
      validateReplicaSnapshot({
        sourceObjects: ["key"],
        targetObjects: ["key"],
        targetContent: "v3",
        targetVersions: 2,
        lagSeconds: 901,
      }),
    /exceeds 900s/,
  );
});

test(
  "MinioReplicationIT mirrors an object and asserts the target object and version history",
  { skip: !integrationEnabled, timeout: 300000 },
  () => {
    const network = uniqueName("dr-net");
    const source = uniqueName("dr-minio-src");
    const target = uniqueName("dr-minio-dst");
    const started = Date.now();
    try {
      docker(["network", "create", network]);
      for (const name of [source, target]) {
        docker([
          "run",
          "-d",
          "--user",
          "0",
          "--name",
          name,
          "--network",
          network,
          "--entrypoint",
          "/opt/bitnami/minio/bin/minio",
          "-e",
          "MINIO_ROOT_USER=minioadmin",
          "-e",
          "MINIO_ROOT_PASSWORD=minioadmin",
          "bitnamilegacy/minio:latest",
          "server",
          "/data",
        ]);
      }
      waitUntil(
        () =>
          docker(
            [
              "exec",
              source,
              "sh",
              "-ec",
              "mc alias set src http://127.0.0.1:9000 minioadmin minioadmin >/dev/null && mc admin info src >/dev/null",
            ],
            { allowFailure: true, timeout: 30000 },
          ).status === 0,
        { attempts: 60, delayMs: 1000, label: "source MinIO" },
      );
      waitUntil(
        () =>
          docker(
            [
              "exec",
              target,
              "sh",
              "-ec",
              "mc alias set dst http://127.0.0.1:9000 minioadmin minioadmin >/dev/null && mc admin info dst >/dev/null",
            ],
            { allowFailure: true, timeout: 30000 },
          ).status === 0,
        { attempts: 60, delayMs: 1000, label: "target MinIO" },
      );
      const script = `
set -e
mc alias set src http://127.0.0.1:9000 minioadmin minioadmin >/dev/null
mc alias set dst http://${target}:9000 minioadmin minioadmin >/dev/null
mc mb src/awap-documents >/dev/null
mc mb dst/awap-documents >/dev/null
mc version enable src/awap-documents >/dev/null
mc version enable dst/awap-documents >/dev/null
printf 'v2' > /tmp/object
mc cp /tmp/object src/awap-documents/key >/dev/null
mc mirror --overwrite --watch=false src/awap-documents dst/awap-documents >/dev/null
printf 'v3' > /tmp/object
mc cp /tmp/object src/awap-documents/key >/dev/null
mc mirror --overwrite --watch=false src/awap-documents dst/awap-documents >/dev/null
`;
      docker(["exec", source, "sh", "-ec", script]);
      const targetContent = docker(["exec", target, "mc", "cat", "dst/awap-documents/key"]).stdout.trim();
      const versions = docker([
        "exec",
        target,
        "mc",
        "ls",
        "--versions",
        "--json",
        "dst/awap-documents",
      ]).stdout
        .split("\n")
        .filter((line) => line.includes('"key":"key"') || line.includes('"name":"key"')).length;
      const sourceObjects = ["key"];
      validateReplicaSnapshot({
        sourceObjects,
        targetObjects: targetContent.length > 0 ? ["key"] : [],
        targetContent,
        targetVersions: versions,
        lagSeconds: Math.floor((Date.now() - started) / 1000),
      });
      mkdirSync("docs/release/evidence", { recursive: true });
      writeFileSync(
        `docs/release/evidence/dr-minio-replication-${Date.now()}.json`,
        `${JSON.stringify(
          {
            kind: "minio-replication-dr-test",
            passed: true,
            sourceObjects,
            targetContent,
            targetVersions: versions,
            lagSeconds: Math.floor((Date.now() - started) / 1000),
            thresholdSeconds: 900,
            generatedAtUtc: new Date().toISOString(),
          },
          null,
          2,
        )}\n`,
      );
    } finally {
      cleanupContainers([source, target]);
      cleanupNetwork(network);
    }
  },
);
