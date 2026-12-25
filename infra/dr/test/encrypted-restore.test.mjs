import assert from "node:assert/strict";
import { chmodSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import {
  cleanupContainers,
  docker,
  integrationEnabled,
  spawn,
  uniqueName,
  waitUntil,
} from "./helpers.mjs";

test(
  "EncryptedRestoreIT decrypts, restores and compares row counts and checksums",
  { skip: !integrationEnabled, timeout: 300000 },
  () => {
    const source = uniqueName("dr-pg-src");
    const target = uniqueName("dr-pg-dst");
    const workdir = mkdtempSync(join(tmpdir(), "dr-encrypted-"));
    const key = "dr-suite-test-passphrase";
    const keyFile = join(workdir, "passphrase");
    const gpgHome = join(workdir, "gnupg");
    mkdirSync(gpgHome, { mode: 0o700 });
    chmodSync(gpgHome, 0o700);
    writeFileSync(keyFile, key);
    const env = { ...process.env, GNUPGHOME: gpgHome };
    try {
      for (const name of [source, target]) {
        docker([
          "run",
          "-d",
          "--name",
          name,
          "-e",
          "POSTGRES_USER=awap",
          "-e",
          "POSTGRES_PASSWORD=awap-test-password",
          "-e",
          "POSTGRES_DB=awap",
          "postgres:16-alpine",
        ]);
        waitUntil(
          () =>
            docker(["exec", name, "psql", "-U", "awap", "-d", "awap", "-Atc", "SELECT 1"], {
              allowFailure: true,
              timeout: 30000,
            }).status === 0,
          { attempts: 60, delayMs: 1000, label: `postgres ${name}` },
        );
      }
      docker([
        "exec",
        source,
        "psql",
        "-U",
        "awap",
        "-d",
        "awap",
        "-v",
        "ON_ERROR_STOP=1",
        "-c",
        "CREATE TABLE encrypted_canary(id serial primary key, payload text); INSERT INTO encrypted_canary(payload) VALUES ('alpha'),('beta'),('gamma');",
      ]);
      docker(["exec", source, "pg_dump", "-U", "awap", "-d", "awap", "-Fc", "-f", "/tmp/awap.dump"]);
      const plain = join(workdir, "awap.dump");
      const encrypted = `${plain}.gpg`;
      docker(["cp", `${source}:/tmp/awap.dump`, plain]);
      const encrypt = spawn(
        "gpg",
        [
          "--batch",
          "--yes",
          "--pinentry-mode",
          "loopback",
          "--passphrase-file",
          keyFile,
          "--symmetric",
          "--cipher-algo",
          "AES256",
          "--output",
          encrypted,
          plain,
        ],
        { env },
      );
      assert.equal(encrypt.status, 0, encrypt.stderr);
      const wrongKey = join(workdir, "wrong-key");
      writeFileSync(wrongKey, "wrong-passphrase");
      const wrong = spawn(
        "gpg",
        [
          "--batch",
          "--yes",
          "--pinentry-mode",
          "loopback",
          "--passphrase-file",
          wrongKey,
          "--decrypt",
          "--output",
          join(workdir, "wrong.dump"),
          encrypted,
        ],
        { env },
      );
      assert.notEqual(wrong.status, 0, "wrong key must not decrypt the backup");
      assert.match(wrong.stderr, /decryption failed|Bad session key|decrypt_error/i);
      const restoredPlain = join(workdir, "restored.dump");
      const decrypt = spawn(
        "gpg",
        [
          "--batch",
          "--yes",
          "--pinentry-mode",
          "loopback",
          "--passphrase-file",
          keyFile,
          "--decrypt",
          "--output",
          restoredPlain,
          encrypted,
        ],
        { env },
      );
      assert.equal(decrypt.status, 0, decrypt.stderr);
      docker(["cp", restoredPlain, `${target}:/tmp/restored.dump`]);
      docker([
        "exec",
        target,
        "pg_restore",
        "-U",
        "awap",
        "-d",
        "awap",
        "--clean",
        "--if-exists",
        "--no-owner",
        "/tmp/restored.dump",
      ]);
      const query =
        "SELECT count(*)::text || ':' || md5(string_agg(row_to_json(t)::text, E'\\n' ORDER BY row_to_json(t)::text)) FROM encrypted_canary t;";
      const sourceDigest = docker(["exec", source, "psql", "-U", "awap", "-d", "awap", "-Atc", query]).stdout.trim();
      const targetDigest = docker(["exec", target, "psql", "-U", "awap", "-d", "awap", "-Atc", query]).stdout.trim();
      assert.equal(targetDigest, sourceDigest, "restored row count and checksum must match the source");
      assert.match(sourceDigest, /^3:[a-f0-9]{32}$/);
      mkdirSync("docs/release/evidence", { recursive: true });
      writeFileSync(
        `docs/release/evidence/dr-encrypted-restore-${Date.now()}.json`,
        `${JSON.stringify(
          {
            kind: "encrypted-restore-dr-test",
            passed: true,
            rowCount: 3,
            checksum: sourceDigest.split(":")[1],
            wrongKeyRejected: true,
            generatedAtUtc: new Date().toISOString(),
          },
          null,
          2,
        )}\n`,
      );
      const evidence = readdirSync("docs/release/evidence")
        .filter((name) => name.startsWith("dr-encrypted-restore-") && name.endsWith(".json"))
        .map((name) => JSON.parse(readFileSync(join("docs/release/evidence", name), "utf8")));
      assert.ok(evidence.some((entry) => entry.passed === true));
    } finally {
      cleanupContainers([source, target]);
      rmSync(workdir, { recursive: true, force: true });
    }
  },
);

test("EncryptedRestoreIT fails on a wrong key with a clear error", () => {
  const workdir = mkdtempSync(join(tmpdir(), "dr-wrong-key-"));
  const gpgHome = join(workdir, "gnupg");
  mkdirSync(gpgHome, { mode: 0o700 });
  chmodSync(gpgHome, 0o700);
  const env = { ...process.env, GNUPGHOME: gpgHome };
  try {
    const plain = join(workdir, "sample.dump");
    const encrypted = `${plain}.gpg`;
    const keyFile = join(workdir, "key");
    const wrongFile = join(workdir, "wrong-key");
    writeFileSync(plain, "PGDMP-sample");
    writeFileSync(keyFile, "correct-passphrase");
    writeFileSync(wrongFile, "wrong-passphrase");
    const encrypt = spawn(
      "gpg",
      [
        "--batch",
        "--yes",
        "--pinentry-mode",
        "loopback",
        "--passphrase-file",
        keyFile,
        "--symmetric",
        "--cipher-algo",
        "AES256",
        "--output",
        encrypted,
        plain,
      ],
      { env },
    );
    assert.equal(encrypt.status, 0, encrypt.stderr);
    const wrong = spawn(
      "gpg",
      [
        "--batch",
        "--yes",
        "--pinentry-mode",
        "loopback",
        "--passphrase-file",
        wrongFile,
        "--decrypt",
        "--output",
        join(workdir, "out.dump"),
        encrypted,
      ],
      { env },
    );
    assert.notEqual(wrong.status, 0);
    assert.match(wrong.stderr, /decryption failed|Bad session key|decrypt_error/i);
  } finally {
    rmSync(workdir, { recursive: true, force: true });
  }
});
