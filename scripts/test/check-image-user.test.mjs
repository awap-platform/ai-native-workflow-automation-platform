import assert from "node:assert/strict";
import test from "node:test";

import {
  checkImages,
  isRequiredUid,
  main,
  parseArgs,
  parseUser,
  REQUIRED_UID,
} from "../check-image-user.mjs";

const image = { name: "awap-backend", image: "ghcr.io/awap-platform/awap-backend:ci" };

function execReturning(stdout, status = 0, stderr = "") {
  return () => ({ status, stdout, stderr });
}

test("parseUser understands empty, numeric and grouped values", () => {
  assert.deepEqual(parseUser(""), { user: null, group: null });
  assert.deepEqual(parseUser("10001"), { user: "10001", group: null });
  assert.deepEqual(parseUser("10001:10001"), { user: "10001", group: "10001" });
  assert.deepEqual(parseUser("root:root"), { user: "root", group: "root" });
});

test("isRequiredUid only accepts the pinned numeric UID", () => {
  assert.equal(isRequiredUid("10001"), true);
  assert.equal(isRequiredUid("10001:10001"), true);
  assert.equal(isRequiredUid("10001x"), false);
  assert.equal(isRequiredUid("0"), false);
  assert.equal(isRequiredUid("root"), false);
  assert.equal(isRequiredUid(""), false);
  assert.equal(isRequiredUid("app:app"), false);
  assert.equal(isRequiredUid(undefined), false);
});

test("checkImages reports an OK result for UID 10001", () => {
  const results = checkImages([image], execReturning("10001:10001"));
  assert.equal(results.length, 1);
  assert.equal(results[0].ok, true);
  assert.match(results[0].reason, /runs as UID 10001/);
});

test("checkImages reports root, empty and zero users as failures", () => {
  assert.equal(checkImages([image], execReturning(""))[0].ok, false);
  assert.match(checkImages([image], execReturning(""))[0].reason, /runs as "root"/);
  assert.equal(checkImages([image], execReturning("0"))[0].ok, false);
  assert.equal(checkImages([image], execReturning("root:root"))[0].ok, false);
});

test("checkImages reports an inspect failure", () => {
  const result = checkImages([image], execReturning("", 1, "no such image"))[0];
  assert.equal(result.ok, false);
  assert.equal(result.configured, null);
  assert.match(result.reason, /docker image inspect failed/);
});

test("parseArgs collects repeated images and an explicit expected UID", () => {
  assert.deepEqual(parseArgs(["--image", "a=ref:a", "--image", "b=ref:b"]), {
    images: [
      { name: "a", image: "ref:a" },
      { name: "b", image: "ref:b" },
    ],
    expected: REQUIRED_UID,
  });
  assert.deepEqual(parseArgs(["--image", "a=ref:a", "--expected", "2000"]).expected, "2000");
});

test("parseArgs rejects malformed input", () => {
  assert.throws(() => parseArgs([]), /At least one --image/);
  assert.throws(() => parseArgs(["--image", "no-separator"]), /expects <name>=<ref>/);
  assert.throws(() => parseArgs(["--image", "a="]), /expects <name>=<ref>/);
  assert.throws(() => parseArgs(["--image", "a=ref", "--expected"]), /requires a UID/);
  assert.throws(() => parseArgs(["--bogus"]), /Unknown argument/);
});

test("main returns 0 when every image is non-root", () => {
  const exec = (command, args) => {
    assert.equal(command, "docker");
    assert.deepEqual(args.slice(0, 2), ["image", "inspect"]);
    return { status: 0, stdout: "10001", stderr: "" };
  };
  assert.equal(main(["--image", "awap-backend=ref"], exec, () => {}), 0);
});

test("main returns 1 and prints a reason when an image is root", () => {
  const lines = [];
  const status = main(["--image", "awap-backend=ref"], execReturning("0"), (line) =>
    lines.push(line),
  );
  assert.equal(status, 1);
  assert.ok(lines.some((line) => line.startsWith("FAIL:")));
});

test("main returns 1 for invalid arguments", () => {
  assert.equal(main([], execReturning("10001"), () => {}), 1);
});
