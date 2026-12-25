import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";
import { integrationEnabled, spawn } from "./helpers.mjs";
import { assertRpoThreshold, validateWalRange } from "../../../scripts/lib/pitr-drill.mjs";

test(
  "PitrRestoreIT restores to a target timestamp and asserts rows before target exist and after target do not",
  { skip: !integrationEnabled, timeout: 600000 },
  () => {
    const runId = `dr-suite-${Date.now()}`;
    const evidenceDir = "docs/release/evidence";
    const result = spawn(
      "sh",
      [
        "scripts/pitr-drill.sh",
        "--evidence-dir",
        evidenceDir,
        "--max-rpo-seconds",
        "900",
        "--run-id",
        runId,
      ],
      { timeout: 600000 },
    );
    assert.equal(result.status, 0, result.stderr);
    const evidence = readdirSync(evidenceDir)
      .filter((name) => name.startsWith("pitr-rpo-") && name.endsWith(".json"))
      .map((name) => JSON.parse(readFileSync(join(evidenceDir, name), "utf8")))
      .find((entry) => String(entry.runId) === runId);
    assert.ok(evidence, "pitr-drill must write JSON evidence for the run");
    assert.equal(evidence.passed, true);
    assert.ok(
      evidence.measuredRpoSeconds <= 900,
      `measured RPO ${evidence.measuredRpoSeconds}s must be within 900s`,
    );
    assert.equal(evidence.restoredAfter, 0, "rows after the target timestamp must not be restored");
    assert.ok(evidence.restoredBefore >= 1, "rows before the target timestamp must be restored");
  },
);

test("PitrRestoreIT fails when measured RPO exceeds the bound or the WAL archive has a gap", () => {
  assert.equal(assertRpoThreshold(900, 900), true);
  assert.throws(
    () => assertRpoThreshold(901, 900),
    /measured RPO 901s exceeds the 900s threshold/,
  );
  assert.throws(
    () => validateWalRange("2026-06-15T04:59:59Z", "2026-06-15T05:00:00Z", "2026-06-15T06:00:00Z"),
    /before/,
  );
  assert.throws(
    () => validateWalRange("2026-06-15T06:00:01Z", "2026-06-15T05:00:00Z", "2026-06-15T06:00:00Z"),
    /after/,
  );
});
