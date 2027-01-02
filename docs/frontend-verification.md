# Frontend verification record

This record captures a reproducible local run of every frontend quality gate on current `main`
(issue #738). Re-run it after frontend dependency, build or lint changes.

## Environment and commit

- Date: 2026-12-31
- Commit: `954b0abedc7c0dd9d679bf50bd63f1d480141366` (`main`)
- Node.js 26, pnpm 12.31.0, TypeScript 7.0.2

## Commands and results

| Command (in `frontend/`) | Result |
|---|---|
| `pnpm install --frozen-lockfile` | lockfile passes supply-chain policies, up to date |
| `pnpm typecheck` | `next typegen && tsc --noEmit` exit 0 |
| `pnpm lint` | 0 errors, 5 pre-existing warnings |
| `pnpm lint:inline` | 0 inline-style occurrences across 0 files |
| `pnpm lint:colors` | 0 hard-coded colours |
| `pnpm lint:console` | `console policy: ok` |
| `pnpm a11y:protocol:check` | screen-reader protocol evidence complete (`docs/accessibility/evidence/2027-01-02-screen-reader-protocol.json`) |
| `pnpm exec jest --runInBand --coverage` | 115 suites, 899 tests, 3 snapshots, 0 failures; coverage 78.23% lines/statements, 83.69% branches, 73.24% functions |
| `pnpm coverage:trend` | coverage ratchet passed (branch tolerance 0) |
| `pnpm coverage:changed` | no changed source lines, changed-line gate passed |
| `pnpm build` | Next.js production build succeeded |
| `pnpm budget` | every route within the 250 KB gzip ceiling |
| `pnpm test:scripts` | 60 guard-script tests pass |

Note: pnpm 12 forwards arguments after `--` to Jest as a literal test-name pattern, so the suite
was run with `pnpm exec jest --runInBand --coverage`, matching the `Frontend` CI job.

## Guard failure proofs

Each frontend guard has a fixture test that proves it fails closed, and all of them pass in
`pnpm test:scripts` (60 tests):

- `scripts/test/check-inline-styles.test.mjs` (inline style violation fails with the file path)
- `scripts/test/check-hardcoded-colors.test.mjs` (hard-coded colour fails)
- `scripts/test/check-console-usage.test.mjs` (console usage fails)
- `scripts/test/check-bundle-budget.test.mjs` (oversized route fails the budget)
- `scripts/test/accessibility-protocol-evidence.test.mjs` (malformed or incomplete evidence fails)
- `scripts/test/changed-line-coverage.test.mjs` (uncovered changed line fails)
- `scripts/test/coverage-trend.test.mjs` (ratchet regression fails)

No suppression, baseline raise or budget increase was needed. `git status --porcelain` is empty
after the run: `.next/` and `coverage/` are ignored build outputs.
