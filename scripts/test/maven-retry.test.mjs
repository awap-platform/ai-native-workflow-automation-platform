// Maven retry wrapper tests (issue 539).
//
// The wrapper is the only retry policy CI and the Docker images share, so the
// tests drive it as a process with a fake `mvn` on PATH: the retry decision, the
// attempt cap, the budget, `Retry-After`, the mirror settings file and the
// stdout contract have to hold before any Maven job trusts it.

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { chmodSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const script = fileURLToPath(new URL("../maven-retry.sh", import.meta.url));

/** Creates a sandbox with a fake `mvn` that runs `body` on every call. */
function sandbox(body = "") {
  const dir = mkdtempSync(join(tmpdir(), "maven-retry-"));
  const counter = join(dir, "calls");
  const argsFile = join(dir, "args");
  const fake = join(dir, "mvn");
  writeFileSync(
    fake,
    [
      "#!/usr/bin/env bash",
      'calls=$(cat "$FAKE_COUNTER" 2>/dev/null || echo 0)',
      'calls=$((calls + 1))',
      'printf "%s" "$calls" > "$FAKE_COUNTER"',
      'printf "%s\\n" "$@" > "$FAKE_ARGS"',
      'prev=""',
      'for arg in "$@"; do',
      '  if [ "$prev" = "-s" ]; then cp "$arg" "$FAKE_SETTINGS" 2>/dev/null || true; fi',
      '  prev=$arg',
      'done',
      body,
      "",
    ].join("\n"),
  );
  chmodSync(fake, 0o755);
  return {
    dir,
    counter,
    argsFile,
    settingsFile: join(dir, "settings-copy.xml"),
    calls: () => Number(readFileSync(counter, "utf8") || "0"),
    args: () => readFileSync(argsFile, "utf8").trim().split("\n"),
    cleanup: () => rmSync(dir, { recursive: true, force: true }),
  };
}

function run(box, args, env = {}) {
  const result = spawnSync("bash", [script, ...args, "--", "mvn", "-B", "verify"], {
    encoding: "utf8",
    env: {
      ...process.env,
      PATH: `${box.dir}:${process.env.PATH}`,
      FAKE_COUNTER: box.counter,
      FAKE_ARGS: box.argsFile,
      FAKE_SETTINGS: box.settingsFile,
      MAVEN_RETRY_BASE_DELAY: "0",
      MAVEN_RETRY_MAX_DELAY: "0",
      ...env,
    },
  });
  return { status: result.status, stdout: result.stdout, stderr: result.stderr };
}

const THROTTLED =
  'echo "[ERROR] Could not transfer artifact org.jacoco:jacoco-maven-plugin:pom:0.8.16 (absent): status code: 429, reason phrase: Too Many Requests"; exit 1';
const SERVER_ERROR =
  'echo "[ERROR] Could not transfer artifact x: status code: 503, reason phrase: Service Unavailable"; exit 1';
const NETWORK = 'echo "[ERROR] Connection reset"; exit 1';
const COMPILE_ERROR = 'echo "[ERROR] COMPILATION ERROR: cannot find symbol"; exit 1';
const NOT_FOUND = 'echo "[ERROR] status code: 404, reason phrase: Not Found"; exit 1';

test("retries a throttled attempt and succeeds", () => {
  const box = sandbox(
    [
      'if [ "$calls" -le 2 ]; then',
      THROTTLED,
      "fi",
      'echo "BUILD SUCCESS"',
    ].join("\n"),
  );
  try {
    const result = run(box, ["--attempts", "4"]);
    assert.equal(result.status, 0);
    assert.equal(box.calls(), 3);
    assert.match(result.stderr, /attempt 1\/4 failed \(throttled \(429\)\)/);
    assert.match(result.stdout, /BUILD SUCCESS/);
  } finally {
    box.cleanup();
  }
});

test("retries 5xx and network failures", () => {
  for (const failure of [SERVER_ERROR, NETWORK]) {
    const box = sandbox([`if [ "$calls" -le 1 ]; then`, failure, "fi", 'echo "ok"'].join("\n"));
    try {
      const result = run(box, ["--attempts", "3"]);
      assert.equal(result.status, 0);
      assert.equal(box.calls(), 2);
    } finally {
      box.cleanup();
    }
  }
});

test("fails fast on a compile error instead of retrying", () => {
  const box = sandbox(COMPILE_ERROR);
  try {
    const result = run(box, ["--attempts", "6"]);
    assert.equal(result.status, 1);
    assert.equal(box.calls(), 1);
    assert.match(result.stderr, /not a retryable failure; failing fast/);
  } finally {
    box.cleanup();
  }
});

test("does not retry a 4xx that is not throttling", () => {
  const box = sandbox(NOT_FOUND);
  try {
    const result = run(box, []);
    assert.equal(result.status, 1);
    assert.equal(box.calls(), 1);
  } finally {
    box.cleanup();
  }
});

test("gives up after --attempts and keeps the command's status", () => {
  const box = sandbox(THROTTLED);
  try {
    const result = run(box, ["--attempts", "2"]);
    assert.equal(result.status, 1);
    assert.equal(box.calls(), 2);
    assert.match(result.stderr, /giving up after \d+s/);
  } finally {
    box.cleanup();
  }
});

test("honours Retry-After from the response", () => {
  const box = sandbox(
    [
      'if [ "$calls" -le 1 ]; then',
      'echo "[ERROR] status code: 429, reason phrase: Too Many Requests";',
      'echo "Retry-After: 1";',
      "exit 1",
      "fi",
      'echo "ok"',
    ].join("\n"),
  );
  try {
    const started = Date.now();
    const result = run(box, ["--attempts", "3", "--max-delay", "5"]);
    assert.equal(result.status, 0);
    assert.equal(box.calls(), 2);
    assert.ok(Date.now() - started >= 900, "the wrapper waited for Retry-After");
  } finally {
    box.cleanup();
  }
});

test("stops when the next wait no longer fits the budget", () => {
  const box = sandbox(THROTTLED);
  try {
    const result = run(box, ["--attempts", "6", "--budget", "1", "--base-delay", "5", "--max-delay", "5"]);
    assert.equal(result.status, 1);
    assert.equal(box.calls(), 1);
    assert.match(result.stderr, /budget does not cover another/);
  } finally {
    box.cleanup();
  }
});

test("backoff stays inside the per-attempt cap", () => {
  const box = sandbox(THROTTLED);
  try {
    const started = Date.now();
    const result = run(box, ["--attempts", "3", "--base-delay", "1", "--max-delay", "1"]);
    assert.equal(result.status, 1);
    assert.equal(box.calls(), 3);
    assert.ok(Date.now() - started < 8000, "three capped retries finish quickly");
  } finally {
    box.cleanup();
  }
});

test("passes the command's stdout through untouched for help:evaluate", () => {
  const box = sandbox('echo "0.80"');
  try {
    const result = run(box, []);
    assert.equal(result.status, 0);
    assert.equal(result.stdout.trim(), "0.80");
    assert.equal(result.stderr, "");
  } finally {
    box.cleanup();
  }
});

test("injects the mirror settings file when MAVEN_MIRROR_URL is set", () => {
  const box = sandbox('echo "ok"');
  try {
    const result = run(box, [], { MAVEN_MIRROR_URL: "https://mirror.example.test/maven?x=1&y=2" });
    assert.equal(result.status, 0);
    const args = box.args();
    assert.deepEqual(args.slice(0, 2), ["-s", args[1]]);
    assert.ok(args[1].endsWith("settings.xml"));
    const settings = readFileSync(box.settingsFile, "utf8");
    assert.match(settings, /<mirrorOf>\*<\/mirrorOf>/);
    assert.match(settings, /https:\/\/mirror\.example\.test\/maven\?x=1&amp;y=2/);
    assert.match(result.stderr, /using Maven mirror/);
  } finally {
    box.cleanup();
  }
});

test("keeps the caller's own --settings when one is given", () => {
  const box = sandbox('echo "ok"');
  try {
    const result = spawnSync(
      "bash",
      [script, "--", "mvn", "-s", "/tmp/caller-settings.xml", "-B", "verify"],
      {
        encoding: "utf8",
        env: {
          ...process.env,
          PATH: `${box.dir}:${process.env.PATH}`,
          FAKE_COUNTER: box.counter,
          FAKE_ARGS: box.argsFile,
          FAKE_SETTINGS: box.settingsFile,
          MAVEN_MIRROR_URL: "https://mirror.example.test/maven",
        },
      },
    );
    assert.equal(result.status, 0);
    assert.deepEqual(box.args(), ["-s", "/tmp/caller-settings.xml", "-B", "verify"]);
  } finally {
    box.cleanup();
  }
});

test("rejects a malformed invocation with exit 2", () => {
  for (const args of [[], ["--attempts", "0", "--", "mvn"], ["--base-delay", "-1", "--", "mvn"], ["--bogus", "--", "mvn"]]) {
    const result = spawnSync("bash", [script, ...args], { encoding: "utf8" });
    assert.equal(result.status, 2, `args ${JSON.stringify(args)} should fail the invocation contract`);
    assert.match(result.stderr, /maven-retry\.sh/);
  }
});

test("no workflow invokes Maven without the wrapper", () => {
  const workflows = fileURLToPath(new URL("../../.github/workflows/", import.meta.url));
  const offenders = [];
  for (const name of readdirSync(workflows).filter((file) => file.endsWith(".yml"))) {
    const lines = readFileSync(join(workflows, name), "utf8").split("\n");
    lines.forEach((line, index) => {
      const trimmed = line.trim();
      if (trimmed.startsWith("#")) return;
      if (!/(^|[\s$({])(\.\/mvnw|mvn)\s/.test(line)) return;
      if (line.includes("scripts/maven-retry.sh")) return;
      offenders.push(`${name}:${index + 1}: ${trimmed}`);
    });
  }
  assert.deepEqual(offenders, [], "every Maven call must go through scripts/maven-retry.sh");
});

test("retries the parent-POM throttling shape Maven uses", () => {
  // Maven phrases this one differently from the plugin download: the CI log said
  // "HTTP Status: 429 and 'parent.relativePath' points at no local POM".
  const message =
    "echo \"[ERROR] Non-resolvable parent POM: Could not transfer artifact org.springframework.boot:spring-boot-starter-parent:pom:4.1.1 from/to central: HTTP Status: 429 and 'parent.relativePath' points at no local POM\"; exit 1";
  for (const failure of [message, message.replace("429", "503")]) {
    const box = sandbox([`if [ "$calls" -le 1 ]; then`, failure, "fi", 'echo "ok"'].join("\n"));
    try {
      const result = run(box, ["--attempts", "3"]);
      assert.equal(result.status, 0);
      assert.equal(box.calls(), 2);
    } finally {
      box.cleanup();
    }
  }
});
