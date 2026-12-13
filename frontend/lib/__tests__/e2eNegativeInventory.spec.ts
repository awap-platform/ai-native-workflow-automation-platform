import { readFileSync, readdirSync } from "node:fs";
import { join } from "node:path";

/**
 * Inventory guard for the nightly `@negative` matrix (issue 541).
 *
 * The nightly job runs `playwright test --grep @negative` on Chromium, Firefox and WebKit. That
 * selection is only meaningful while:
 *
 * 1. the tagged specs still exist (a rename or a dropped tag must not silently empty the matrix), and
 * 2. no tagged spec is excluded on *every* trigger — a negative spec that is neither in the mocked
 *    PR run nor in the stack-mode allowlist would never execute anywhere.
 *
 * Playwright itself cannot be imported here (it needs a browser runtime, not jsdom), so this reads
 * the spec sources and the config the same way a reviewer would. The exact inventory is a snapshot:
 * adding or removing a `@negative` test has to update it, which is the point.
 */

const E2E_DIR = join(process.cwd(), "e2e");
const CONFIG = join(process.cwd(), "playwright.config.ts");

/** Files whose specs run in the dependency-free PR mode (everything not stack-gated). */
export function negativeSpecFiles(): string[] {
  return readdirSync(E2E_DIR)
    .filter((entry) => entry.endsWith(".spec.ts"))
    .filter((entry) => readFileSync(join(E2E_DIR, entry), "utf8").includes('tag: "@negative"'))
    .sort();
}

/** Every spec excluded unless a stack flag is set, as declared by `testIgnore`. */
export function stackOnlySpecs(): string[] {
  const config = readFileSync(CONFIG, "utf8");
  return [...config.matchAll(/"\*\*\/([a-z0-9-]+\.spec\.ts)"/g)].map((match) => match[1] ?? "");
}

/** Counts `tag: "@negative"` occurrences per file. */
export function negativeTagsByFile(): Record<string, number> {
  const counts: Record<string, number> = {};
  for (const entry of readdirSync(E2E_DIR).filter((file) => file.endsWith(".spec.ts"))) {
    const matches = readFileSync(join(E2E_DIR, entry), "utf8").match(/tag: "@negative"/g);
    if (matches) {
      counts[entry] = matches.length;
    }
  }
  return counts;
}

describe("nightly @negative inventory", () => {
  it("keeps exactly the reviewed set of tagged specs", () => {
    expect(negativeTagsByFile()).toEqual({
      "auth-journey.spec.ts": 1,
      "authorization-live.spec.ts": 4,
      "authorization.spec.ts": 3,
      "error-states.spec.ts": 2,
    });
  });

  it("runs at least one tagged spec without a stack", () => {
    const stackOnly = new Set(stackOnlySpecs());
    const mocked = negativeSpecFiles().filter((file) => !stackOnly.has(file));

    // The nightly matrix uses the mocked shape (no Compose stack), so this is what it selects.
    expect(mocked).toEqual([
      "auth-journey.spec.ts",
      "authorization.spec.ts",
      "error-states.spec.ts",
    ]);
  });

  it("matches the selection Playwright reports for the PR mode", () => {
    // `pnpm exec playwright test --grep @negative --list` reports 6 tests in 3 files; the static
    // inventory must agree, or the matrix would run a different set than the one reviewed.
    const stackOnly = new Set(stackOnlySpecs());
    const counts = negativeTagsByFile();
    const mocked = negativeSpecFiles().filter((file) => !stackOnly.has(file));
    const selected = mocked.reduce((total, file) => total + (counts[file] ?? 0), 0);

    expect(selected).toBe(6);
    // The stack-mode half is excluded from PR mode on purpose and runs in the End-to-End Tests job.
    const stackTagged = negativeSpecFiles().filter((file) => stackOnly.has(file));
    expect(stackTagged).toEqual(["authorization-live.spec.ts"]);
    expect(counts["authorization-live.spec.ts"]).toBe(4);
  });

  it("recognises the stack-gated specs the config excludes", () => {
    expect(stackOnlySpecs().length).toBeGreaterThanOrEqual(6);
    expect(stackOnlySpecs()).toEqual(
      expect.arrayContaining(["live-journey.spec.ts", "copilot-journey.spec.ts"]),
    );
  });
});
