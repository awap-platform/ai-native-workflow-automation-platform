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

const FAKE_DOCKER = String.raw`#!/bin/sh
echo "docker $*" >> "$FAKE_DOCKER_LOG"
case "$1" in
  run)
    case "$*" in
      *"pg_restore --list"*)
        payload=$(cat)
        case "$payload" in
          "PGDMP-valid-"*) exit 0 ;;
          *) echo "pg_restore: error: input is not a valid archive" >&2; exit 1 ;;
        esac
        ;;
      *"--name "*)
        echo "container-id"
        exit 0
        ;;
      *"--entrypoint java"*)
        echo "Flyway validated 80 migrations"
        exit 0
        ;;
      *) echo "unexpected docker run: $*" >&2; exit 1 ;;
    esac
    ;;
  exec)
    case "$*" in
      *"pg_isready"*) exit 0 ;;
      *"pg_roles"*) exit 0 ;;
      *"pg_stat_user_tables"*) echo "3"; exit 0 ;;
      *"pg_restore"*) cat >/dev/null; exit 0 ;;
      *"psql"*) exit 0 ;;
      *) echo "unexpected docker exec: $*" >&2; exit 1 ;;
    esac
    ;;
  rm) exit 0 ;;
  *) echo "unexpected docker command: $*" >&2; exit 1 ;;
esac
`;

const FAKE_GPG = String.raw`#!/bin/sh
pass=$(cat)
out=""
prev=""
last=""
for arg in "$@"; do
  if [ "$prev" = "--output" ]; then out="$arg"; fi
  prev="$arg"
  last="$arg"
done
if [ "$pass" != "$FAKE_GPG_KEY" ]; then
  echo "gpg: decryption failed: Bad session key" >&2
  exit 2
fi
if [ "$FAKE_GPG_EMPTY" = "1" ]; then
  : > "$out"
  exit 0
fi
printf 'PGDMP-valid-archive' > "$out"
exit 0
`;

function setup() {
  const dir = mkdtempSync(join(tmpdir(), "restore-encrypted-"));
  const tmp = join(dir, "tmp");
  mkdirSync(tmp);
  const docker = join(dir, "docker");
  const gpg = join(dir, "fake-gpg");
  writeFileSync(docker, FAKE_DOCKER);
  writeFileSync(gpg, FAKE_GPG);
  chmodSync(docker, 0o755);
  chmodSync(gpg, 0o755);
  return { dir, tmp, docker, gpg, log: join(dir, "docker.log") };
}

function env(ctx, extra = {}) {
  return {
    ...process.env,
    PATH: `${ctx.dir}:${process.env.PATH}`,
    FAKE_DOCKER_LOG: ctx.log,
    GPG_CMD: ctx.gpg,
    TMPDIR: ctx.tmp,
    BACKEND_IMAGE: "fake-backend:test",
    EVIDENCE_DIR: join(ctx.dir, "evidence"),
    COMMIT: "abcdef1234567890",
    RUN_ID: "test",
    RESTORE_READY_ATTEMPTS: "1",
    RESTORE_READY_DELAY: "0",
    ...extra,
  };
}

function backup(ctx, name, content = "encrypted-bytes") {
  const path = join(ctx.dir, name);
  writeFileSync(path, content);
  return path;
}

function run(ctx, args, extra = {}) {
  return spawnSync("sh", ["scripts/restore-drill.sh", ...args], {
    encoding: "utf8",
    env: env(ctx, extra),
  });
}

function logText(ctx) {
  return existsSync(ctx.log) ? readFileSync(ctx.log, "utf8") : "";
}

test("restoreDrillScript.test.mjs decrypts an encrypted sample before restore and validates it", () => {
  const ctx = setup();
  try {
    const file = backup(ctx, "awap-20260101T000000Z.dump.gz.gpg");
    const result = run(ctx, ["--backup-file", file], {
      FAKE_GPG_KEY: "correct-passphrase",
      BACKUP_ENCRYPTION_KEY: "correct-passphrase",
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /Flyway validate matched; drill PASSED/);
    assert.match(logText(ctx), /pg_restore --list/);
    assert.equal(readdirSync(ctx.tmp).length, 0, "decrypted plaintext must be removed");
    assert.doesNotMatch(result.stdout + result.stderr, /correct-passphrase/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs reads the key from a file and accepts the previous key during rotation", () => {
  const ctx = setup();
  try {
    const file = backup(ctx, "awap-20260101T000000Z.dump.gz.gpg");
    const keyFile = join(ctx.dir, "backup-key");
    writeFileSync(keyFile, "previous-passphrase");
    const result = run(ctx, ["--backup-file", file], {
      BACKUP_ENCRYPTION_KEY: "current-passphrase",
      BACKUP_ENCRYPTION_KEY_PREVIOUS_FILE: keyFile,
      FAKE_GPG_KEY: "previous-passphrase",
    });
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /drill PASSED/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs fails with a clear message when the key is missing or wrong", () => {
  const ctx = setup();
  try {
    const file = backup(ctx, "awap-20260101T000000Z.dump.gz.gpg");
    const missing = run(ctx, ["--backup-file", file], { FAKE_GPG_KEY: "k", BACKUP_ENCRYPTION_KEY: "" });
    assert.equal(missing.status, 1);
    assert.match(missing.stderr, /ALERT encrypted backup .* requires BACKUP_ENCRYPTION_KEY/);
    assert.doesNotMatch(logText(ctx), /pg_restore --list/);

    const wrong = run(ctx, ["--backup-file", file], {
      FAKE_GPG_KEY: "different-passphrase",
      BACKUP_ENCRYPTION_KEY: "supplied-passphrase",
    });
    assert.equal(wrong.status, 1);
    assert.match(wrong.stderr, /ALERT could not decrypt backup .*wrong encryption key/);
    assert.doesNotMatch(logText(ctx), /pg_restore --list/);
    assert.equal(readdirSync(ctx.tmp).length, 0, "failed decrypt must remove temporary plaintext");
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs fails when a plaintext dump is presented to the encrypted restore path", () => {
  const ctx = setup();
  try {
    const file = backup(ctx, "awap-20260101T000000Z.dump.gz", "PGDMP-valid-archive");
    const result = run(ctx, ["--backup-file", file, "--require-encrypted"]);
    assert.equal(result.status, 1);
    assert.match(result.stderr, /ALERT plaintext backup .* refused \(encrypted backup required\)/);
    assert.doesNotMatch(logText(ctx), /pg_restore --list/);

    const envRefused = run(ctx, ["--backup-file", file], { REQUIRE_ENCRYPTED_BACKUP: "1" });
    assert.equal(envRefused.status, 1);
    assert.match(envRefused.stderr, /plaintext backup .* refused/);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});

test("restoreDrillScript.test.mjs fails when decryption produces an empty file", () => {
  const ctx = setup();
  try {
    const file = backup(ctx, "awap-20260101T000000Z.dump.gz.gpg");
    const result = run(ctx, ["--backup-file", file], {
      FAKE_GPG_KEY: "correct-passphrase",
      FAKE_GPG_EMPTY: "1",
      BACKUP_ENCRYPTION_KEY: "correct-passphrase",
    });
    assert.equal(result.status, 1);
    assert.match(result.stderr, /ALERT corrupt backup file .*\(decryption produced an empty file\)/);
    assert.equal(readdirSync(ctx.tmp).length, 0);
  } finally {
    rmSync(ctx.dir, { recursive: true, force: true });
  }
});
