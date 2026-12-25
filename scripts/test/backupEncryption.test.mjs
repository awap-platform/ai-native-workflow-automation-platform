import assert from "node:assert/strict";
import {
  chmodSync,
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  readdirSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { parse } from "yaml";

const KEY = "test-passphrase-not-a-real-key-7f3a";

function jobScripts() {
  const job = parse(readFileSync("infra/k8s/base/pg-backup-cronjob.yaml", "utf8"));
  const pod = job.spec.jobTemplate.spec.template.spec;
  const dump = pod.initContainers.find((container) => container.name === "pgdump");
  const upload = pod.containers.find((container) => container.name === "upload");
  return {
    dump: dump.command[dump.command.length - 1],
    upload: upload.command[upload.command.length - 1],
  };
}

function shim(dir, name, body) {
  const path = join(dir, name);
  writeFileSync(path, `#!/bin/sh\n${body}\n`);
  chmodSync(path, 0o755);
  return path;
}

function baseEnv(dir, extra = {}) {
  return {
    ...process.env,
    PATH: `${dir}:${process.env.PATH}`,
    HOME: dir,
    GNUPGHOME: join(dir, "gnupg"),
    TMPDIR: dir,
    BACKUP_DIR: join(dir, "backup"),
    STATUS_DIR: join(dir, "status"),
    BACKUP_ENCRYPTION_KEY: KEY,
    DB_URL: "jdbc:postgresql://postgres:5432/awap",
    DB_USER: "awap",
    DB_PASSWORD: "db-secret-not-logged",
    ...extra,
  };
}

function setup(dir) {
  mkdirSync(join(dir, "backup"), { recursive: true });
  mkdirSync(join(dir, "status"), { recursive: true });
  mkdirSync(join(dir, "gnupg"), { recursive: true, mode: 0o700 });
  chmodSync(join(dir, "gnupg"), 0o700);
  shim(dir, "apk", "exit 0");
  shim(
    dir,
    "pg_dump",
    `for arg in "$@"; do
  case "$arg" in
    --file=*) printf 'PGDMP-valid-archive-bytes' > "\${arg#--file=}" ;;
  esac
done
exit 0`,
  );
  shim(
    dir,
    "mc",
    `echo "mc $*" >> "${join(dir, "mc.log")}"
exit 0`,
  );
}

test("backupEncryption.test.mjs encrypts a sample dump, decrypts it and restores the original bytes", () => {
  const dir = mkdtempSync(join(tmpdir(), "backup-encrypt-"));
  try {
    setup(dir);
    const { dump } = jobScripts();
    const encrypt = spawnSync("sh", ["-ec", dump], { cwd: dir, env: baseEnv(dir), encoding: "utf8" });
    assert.equal(encrypt.status, 0, encrypt.stderr);
    const files = readdirSync(join(dir, "backup"));
    const encrypted = files.filter((name) => name.endsWith(".dump.gz.gpg"));
    assert.equal(encrypted.length, 1);
    assert.equal(files.some((name) => name.endsWith(".dump.gz") && !name.endsWith(".gpg")), false);
    assert.ok(existsSync(join(dir, "backup", `${encrypted[0]}.sha256`)));
    assert.match(readFileSync(join(dir, "backup", `${encrypted[0]}.sha256`), "utf8"), /^[a-f0-9]{64}\s+awap-/);
    assert.doesNotMatch(encrypt.stdout + encrypt.stderr, new RegExp(KEY));
    assert.doesNotMatch(encrypt.stdout + encrypt.stderr, /db-secret-not-logged/);

    const decrypted = join(dir, "decrypted.dump");
    const decrypt = spawnSync(
      "gpg",
      [
        "--batch",
        "--yes",
        "--pinentry-mode",
        "loopback",
        "--passphrase",
        KEY,
        "--decrypt",
        "--output",
        decrypted,
        join(dir, "backup", encrypted[0]),
      ],
      { env: baseEnv(dir), encoding: "utf8" },
    );
    assert.equal(decrypt.status, 0, decrypt.stderr);
    assert.equal(readFileSync(decrypted, "utf8"), "PGDMP-valid-archive-bytes");
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("backupEncryption.test.mjs refuses to upload when encryption output is empty or the checksum is missing", () => {
  const dir = mkdtempSync(join(tmpdir(), "backup-empty-"));
  try {
    setup(dir);
    shim(
      dir,
      "gpg",
      `out=""
for arg in "$@"; do
  case "$arg" in
    --output) out="$2" ;;
  esac
done
: > "$out"
exit 0`,
    );
    const { dump } = jobScripts();
    const failed = spawnSync("sh", ["-ec", dump], { cwd: dir, env: baseEnv(dir), encoding: "utf8" });
    assert.notEqual(failed.status, 0);
    assert.equal(existsSync(join(dir, "backup", "awap-placeholder")), false);

    const uploadDir = mkdtempSync(join(tmpdir(), "backup-upload-"));
    try {
      setup(uploadDir);
      const { upload } = jobScripts();
      const noArtifact = spawnSync("sh", ["-ec", upload], {
        cwd: uploadDir,
        env: baseEnv(uploadDir),
        encoding: "utf8",
      });
      assert.equal(noArtifact.status, 1);
      assert.match(noArtifact.stderr, /no encrypted backup artifact to upload/);
      assert.doesNotMatch(readFileSync(join(uploadDir, "mc.log"), "utf8"), /mc cp /);

      writeFileSync(join(uploadDir, "backup", "awap-20260101T000000Z.dump.gz.gpg"), "");
      writeFileSync(join(uploadDir, "backup", "awap-20260101T000000Z.dump.gz.gpg.sha256"), "");
      const empty = spawnSync("sh", ["-ec", upload], {
        cwd: uploadDir,
        env: baseEnv(uploadDir),
        encoding: "utf8",
      });
      assert.equal(empty.status, 1);
      assert.match(empty.stderr, /encrypted backup artifact is empty/);
      assert.doesNotMatch(readFileSync(join(uploadDir, "mc.log"), "utf8"), /mc cp /);
    } finally {
      rmSync(uploadDir, { recursive: true, force: true });
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test("backupEncryption.test.mjs uploads only encrypted artifacts with checksums after enabling SSE-S3", () => {
  const dir = mkdtempSync(join(tmpdir(), "backup-upload-ok-"));
  try {
    setup(dir);
    const { dump, upload } = jobScripts();
    const encrypt = spawnSync("sh", ["-ec", dump], { cwd: dir, env: baseEnv(dir), encoding: "utf8" });
    assert.equal(encrypt.status, 0, encrypt.stderr);

    const result = spawnSync("sh", ["-ec", upload], {
      cwd: dir,
      env: baseEnv(dir, { MINIO_ENDPOINT: "http://minio:9000", MINIO_ACCESS_KEY: "a", MINIO_SECRET_KEY: "s" }),
      encoding: "utf8",
    });
    assert.equal(result.status, 0, result.stderr);
    const log = readFileSync(join(dir, "mc.log"), "utf8");
    assert.match(log, /mc encrypt set SSE-S3 backup\/awap-postgres-backups/);
    assert.ok(log.indexOf("mc encrypt set SSE-S3") < log.indexOf("mc cp "));
    assert.match(log, /mc cp .*\.dump\.gz\.gpg backup\/awap-postgres-backups\//);
    assert.match(log, /mc cp .*\.dump\.gz\.gpg\.sha256 backup\/awap-postgres-backups\//);
    assert.doesNotMatch(log, /\.dump\.gz "|\.dump\.gz backup/);

    writeFileSync(join(dir, "backup", "awap-20260101T000000Z.dump.gz.gpg"), "tampered");
    writeFileSync(join(dir, "backup", "awap-20260101T000000Z.dump.gz.gpg.sha256"), "0".repeat(64) + "  wrong.dump.gz.gpg\n");
    const tampered = spawnSync("sh", ["-ec", upload], {
      cwd: dir,
      env: baseEnv(dir, { MINIO_ENDPOINT: "http://minio:9000", MINIO_ACCESS_KEY: "a", MINIO_SECRET_KEY: "s" }),
      encoding: "utf8",
    });
    assert.equal(tampered.status, 1);
    assert.match(tampered.stderr, /FAILED|FAILED open or read|WARNING/);
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});
