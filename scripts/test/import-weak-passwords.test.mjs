import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";

import {
  HEADER_PREFIX,
  MINIMUM_ENTRIES,
  canonicalSha256,
  main,
  normaliseEntries,
  renderChecksum,
  renderList,
} from "../security/import-weak-passwords.mjs";

const SAMPLE = [
  "Password",
  "123456",
  " 123456 ",
  "# a comment from an upstream file",
  "",
  "QWERTY",
  "letmein",
].join("\n");

/** A list with enough entries to satisfy the minimum count. */
function enoughEntries(count = MINIMUM_ENTRIES) {
  return Array.from({ length: count }, (_, index) => `weak-${index}`).join("\n");
}

test("normalises, de-duplicates and sorts the entries", () => {
  assert.deepEqual(normaliseEntries(SAMPLE), ["123456", "letmein", "password", "qwerty"]);
});

test("rejects an entry longer than the maximum", () => {
  assert.throws(() => normaliseEntries("a".repeat(129)), /longer than 128/);
});

test("the canonical checksum is order and duplicate independent", () => {
  assert.equal(
    canonicalSha256(["b", "a"]),
    canonicalSha256(["a", "b", "a"].filter((value, index, all) => all.indexOf(value) === index)),
  );
  assert.match(canonicalSha256(["a"]), /^[0-9a-f]{64}$/);
});

test("the rendered list carries the provenance header and the entries", () => {
  const body = renderList(["123456", "password"], {
    retrieved: "2026-12-11",
    sha256: canonicalSha256(["123456", "password"]),
  });
  const lines = body.split("\n");

  assert.ok(lines[0].startsWith(HEADER_PREFIX));
  assert.ok(lines.some((line) => line.startsWith("# source: SecLists 10k-most-common.txt (MIT)")));
  assert.ok(lines.some((line) => line.startsWith("# retrieved: 2026-12-11")));
  assert.ok(lines.includes("123456"));
  assert.ok(lines.includes("password"));
  assert.ok(body.endsWith("\n"));
});

test("the checksum file body is the hash and a newline", () => {
  assert.equal(renderChecksum("abc"), "abc\n");
});

test("an input below the minimum count is refused instead of shipped", async () => {
  const root = mkdtempSync(join(tmpdir(), "awap-weak-"));
  const input = join(root, "small.txt");
  const target = join(root, "list.txt");
  writeFileSync(input, SAMPLE, "utf8");

  const code = await main(["--input", input, "--target", target]);

  assert.equal(code, 1);
  assert.throws(() => readFileSync(target, "utf8"), /ENOENT/);
});

test("a full input is written with its checksum and a rerun is a no-op", async () => {
  const root = mkdtempSync(join(tmpdir(), "awap-weak-"));
  const input = join(root, "full.txt");
  const target = join(root, "list.txt");
  writeFileSync(input, enoughEntries(), "utf8");

  assert.equal(await main(["--input", input, "--target", target, "--date", "2026-12-11"]), 0);
  const body = readFileSync(target, "utf8");
  const checksum = readFileSync(`${target}.sha256`, "utf8").trim();
  assert.match(checksum, /^[0-9a-f]{64}$/);
  assert.ok(body.includes("# retrieved: 2026-12-11"));
  assert.ok(body.includes(checksum));

  // The generated file is itself a valid input: the canonical form round-trips.
  const again = join(root, "again.txt");
  writeFileSync(again, body, "utf8");
  assert.equal(await main(["--input", again, "--target", join(root, "second.txt"), "--date", "2026-12-11"]), 0);
  // Re-importing a generated file with the same date reproduces it byte for byte: the header, the
  // order and the checksum are all deterministic.
  assert.equal(readFileSync(join(root, "second.txt"), "utf8"), body);

  assert.equal(await main(["--input", input, "--target", target, "--date", "2026-12-11"]), 0);
});

test("an unreadable source is exit 2 and an unknown argument is rejected", async () => {
  const root = mkdtempSync(join(tmpdir(), "awap-weak-"));
  assert.equal(await main(["--input", join(root, "absent.txt"), "--target", join(root, "x.txt")]), 2);
  await assert.rejects(main(["--nope"]), /Unknown argument/);
});
