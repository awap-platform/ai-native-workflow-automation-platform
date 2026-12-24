# Coverage ratchet (issue #196)

## Scope: what this document gates

The bundle gate, the changed-line gate and the trend files below apply to the **backend**
(`awap-identity` and `awap-common` JaCoCo reports). The frontend has a separate gate:
`frontend/scripts/coverage-trend.mjs` compares the Istanbul summary with
`frontend/scripts/coverage-baseline.json`, `frontend/jest.config.ts` holds the global Jest floors,
and `check-changed-line-coverage.mjs` covers changed lines. Since issue 546 the frontend ratchet
enforces statements, functions, lines **and branches**: branch coverage has zero tolerance, cannot
move downward and is reported per file below the 60% warning floor. `CLAUDE.md` states the
project-wide coverage rule, and this section records exactly how far each side enforces it
(issue 431).

The project target is line ≥ 80% and branch ≥ 95%. The JaCoCo bundle gate used to
enforce only 55% line / 35% branch, which allowed large uncovered areas to merge.
This document records the measured baseline, the ratchet steps, target dates,
ownership and the enforcement mechanics.

## Ownership

- **Owner:** @awap-platform/maintainers (single maintainer).
- **Review cadence:** first Monday of every month; the trend artifact and
  `docs/coverage/trend.json` are compared and the next step is scheduled.
- **Who approves a step:** the owner opens the ratchet PR (or activates the Maven
  profile), states the new measured baseline, and treats a red gate as a blocker.
- **Escalation:** if a step cannot be reached by its date, the owner records the
  gap and the remediation plan in this file; the step does not silently slip.

## Measured baseline (2026-11-10)

| Module | Line | Branch | Gated |
|--------|------|--------|-------|
| `awap-identity` (bundle, exclusions applied) | 85.72% (8758/10206) | 71.93% (2196/3059) | Yes, 80/60 |
| `awap-common` (shared kernel) | 96.75% (149/160) | 84.38% (27/32) | Trend only |
| `com.awap.organization` packages | 100% (350/350) | 100% (34/34) | Yes, class and package 95/90 |

The full per-package snapshot is committed in
[`docs/coverage/trend.json`](coverage/trend.json) and
[`docs/coverage/trend-common.json`](coverage/trend-common.json).

The recorded bundle baseline is deliberately floored below the local measurement
(identity 85.50% / 71.50%, common 96.50% / 84.00%) to absorb small environment
variance while still failing any meaningful regression. The active JaCoCo minimum
(80% line / 60% branch) remains the hard gate.

## Ratchet steps

| Step | Bundle line | Bundle branch | Status | Target date | Activation |
|------|-------------|---------------|--------|-------------|------------|
| 1 | 0.80 | 0.60 | **Active** | 2026-11-10 | default properties |
| 2 | 0.80 | 0.75 | Planned | 2027-01-31 | `-Pcoverage-step2` / default properties |
| 3 | 0.80 | 0.90 | Planned | 2027-04-30 | `-Pcoverage-step3` / default properties |

Step 2 needs roughly 3.1 branch points (about 94 branches) above the current 71.93%.
Step 3 reaches the constitution branch target. Dates are reviewed monthly and can
only move earlier without a written exception here.

The minimums are Maven properties in
[`backend/pom.xml`](../backend/pom.xml):

```xml
<coverage.bundle.line.min>0.80</coverage.bundle.line.min>
<coverage.bundle.branch.min>0.60</coverage.bundle.branch.min>
```

`coverage-step2` and `coverage-step3` profiles override only the branch minimum.
The CI log prints the active values in the `Report coverage minimums` step.

## Class-level gates

Critical classes must stay at line ≥ 95% / branch ≥ 90%. In addition to the
existing notification, workflow-expression, saga, organization and position gates,
issue #196 added:

- `com.awap.ai.application.AiBudgetGuard`
- `com.awap.ai.application.AiNodeService`
- `com.awap.file.application.FileScanEventBus`
- `com.awap.webhook.infrastructure.WebhookVerifier`
- `com.awap.engine.application.NodeTimeoutHandler`

## Changed-line coverage

[`scripts/check-changed-line-coverage.mjs`](../scripts/check-changed-line-coverage.mjs)
intersects added Java lines from `git diff <base>...HEAD` with the JaCoCo XML
report. A changed executable line without coverage fails the build at the 100%
threshold. Generated code and DTO/config paths are excluded by explicit patterns:

- `**/interfaces/dto/**`
- `**/config/**`
- `**/generated-sources/**`
- `**/*MapperImpl.java`
- `**/IdentityApplication.java`

A changed Java file missing from the JaCoCo report is treated as uncovered, so a
new production class cannot bypass the check by never being loaded.

## Generated baseline document (issue #197)

[`scripts/coverage-baseline.mjs`](../scripts/coverage-baseline.mjs) renders
[`docs/coverage-baseline.md`](coverage-baseline.md) from the JaCoCo CSV **and**
XML reports. It cross-checks both formats, applies the bundle exclusions, lists
every module aggregate and every class-level gate, and embeds a machine-readable
copy of the values for the PR delta.

The document is generated; never edit it by hand. Regenerate it after a clean
build (JaCoCo appends to `target/jacoco.exec`, so an incremental `verify` can
report lines that the current run did not execute):

```bash
cd backend && ./mvnw -B clean verify
cd ..
make coverage-baseline
```

CI fails when the committed document drifts:

```bash
make coverage-baseline-check
```

The `Coverage baseline drift` CI step runs the same check, uploads the
`coverage-baseline` artifact and posts the delta as a PR comment. The generator's
tests (`scripts/test/coverage-baseline.test.mjs`) cover a stale document, a
missing report, a malformed CSV, a CSV/XML mismatch and a module without classes.

## Trend report and regression gate

[`scripts/coverage-trend.mjs`](../scripts/coverage-trend.mjs) aggregates the JaCoCo
CSV into the bundle and per-package ratios, compares them with the committed
baseline and the active minimum, and fails when either the minimum or the recorded
value regresses. CI publishes the current snapshot as the `coverage-trend`
artifact and writes a table to the job summary.

Update the baseline only after an intentional, reviewed improvement:

```bash
cd backend
./mvnw -B verify
node ../scripts/coverage-trend.mjs \
  --csv identity/target/site/jacoco/jacoco.csv \
  --baseline ../docs/coverage/trend.json \
  --write
node ../scripts/coverage-trend.mjs \
  --csv common/target/site/jacoco/jacoco.csv \
  --baseline ../docs/coverage/trend-common.json \
  --write
```

## Gate self-tests

The gate scripts are covered by tests that deliberately feed uncovered and
regressed input:

- `scripts/test/check-changed-line-coverage.test.mjs` — fully covered lines pass,
  an uncovered changed line fails, a missing JaCoCo entry fails, and generated
  files are excluded.
- `scripts/test/coverage-trend.test.mjs` — meeting the baseline passes, dropping
  below the minimum fails, and a regression above the minimum still fails.
- `scripts/test/coverage-baseline.test.mjs` — a matching document passes, a stale
  or missing document fails, and malformed, missing or mismatched reports fail.

Which job runs them depends on the trigger (issue #425, see
[the gate ownership matrix](#gate-ownership-matrix-issue-425) and the exit contract in
[`ci-gates.md`](ci-gates.md)):

| Gate | Job | Trigger | Required |
| --- | --- | --- | --- |
| Bundle minimums, changed-line coverage, coverage trend and baseline drift | `Backend` (`ci.yml`) | every PR and push | yes |
| Scoped PIT profile | `Backend mutation` (`ci.yml`) | PRs that touch `backend/**` | yes (issue 524) |
| All six PIT profiles | `Mutation (full suite)` (`nightly.yml`) | nightly 02:00 UTC, `workflow_dispatch` | no, but a repeated failure opens an issue (issue 531) |
| The tooling tests above | `Backend` (`ci.yml`) | every PR and push | yes |

This table is asserted by `scripts/test/docs-gate-alignment.test.mjs`: it fails when a documented
job or gate marker disappears from the workflows, in `Observability Checks` on every PR and in
the nightly `Gate ownership` job (issue 535).

The `Backend` job uploads `jacoco-report`, `coverage-trend` and `coverage-baseline`; the PIT jobs
upload `pit-report` (`ci.yml`) and `pit-report-nightly` (`nightly.yml`).

## Gate ownership matrix (issue #425)

Splitting the backend job and moving mutation testing to a nightly run is only acceptable while every
gate keeps running on some trigger. `scripts/ci/gate-matrix.mjs` encodes the matrix below and fails
when a marker disappears from **both** workflows.

| Gate | Trigger | Where |
| --- | --- | --- |
| Build + unit + integration tests, Pact provider verification | every PR and push | `ci.yml` → Backend |
| JaCoCo bundle minimums, changed-line coverage, coverage baseline ratchet | every PR and push | `ci.yml` → Backend |
| Spotless, Jackson BOM floor, SBOM | every PR and push | `ci.yml` → Backend |
| PIT mutation, **changed profile only** — **required check** | every PR that touches `backend/**` | `ci.yml` → Backend mutation |
| PIT mutation, all six profiles | nightly 02:00 UTC and `workflow_dispatch` | `nightly.yml` → Mutation (full suite) |
| Gate ownership + feedback-time budget | nightly and `workflow_dispatch` | `nightly.yml` → Gate ownership |
| Frontend lint, types, jest, Playwright E2E | every PR and push | `ci.yml` → Frontend / End-to-end |
| Playwright `@negative` suite on Chromium, Firefox and WebKit | nightly 02:00 UTC and `workflow_dispatch` | `nightly.yml` → E2E @negative (matrix) |
| Knowledge `embedding` → `lexical_vector` migration on the real OpenSearch | every PR and push | `ci.yml` → End-to-end (E2E) |
| OpenAPI lint, controller coverage, breaking-change gate | every PR and push | `ci.yml` → OpenAPI |
| Secrets, dependencies, containers | every PR and push | `ci.yml` → Gitleaks / OWASP / Trivy |

`Backend mutation` is a **required** branch-protection check (issue 524), not an advisory one: the
profile a change touches has to survive mutation testing before the PR can merge. The job reports
success from an explicit step (`no backend change; mutation not applicable`) when the selector
returns `none`, so a frontend-only or docs-only PR gets a green required check instead of waiting on
a skipped job. The policy lives exactly once in `scripts/apply-branch-protection.sh`
(`REQUIRED_CHECKS`) and is mirrored in `settings/branch-protection.json`; the
`Branch Protection Drift` workflow fails when the live protection on `main` disagrees with it.
Renaming the job therefore has to update both files, or the drift check — not a reviewer — is what
notices.

`scripts/ci/select-pit-profile.mjs` maps a change set onto the profile that owns it
(`identity/**` → `-Ppit`, `common/**/knowledge/**` → `-Ppit-knowledge`, notification/saga/organization
packages to theirs). A pom change or an unknown backend path falls back to **all** profiles, and a
frontend-only or docs-only change runs none — the fallback is deliberately the safe direction.

Feedback-time budget (`scripts/ci/report-durations.mjs`): PR P50 < 20 min, P95 < 30 min, nightly
P95 < 60 min, measured from the run start (`startedAt`) to completion so time spent queued for a
runner is not charged to the CI budget. The nightly job prints the table and fails when a budget
is missed.

## Frontend branch coverage ratchet (issue 546)

The frontend gate closes the branch-coverage gap recorded in `CLAUDE.md`:

- `frontend/scripts/coverage-trend.mjs` compares the Istanbul summary against
  `frontend/scripts/coverage-baseline.json` (committed floor after issue 546: statements 75.70%,
  branches 82.50%, functions 70.70%, lines 75.70%, measured at 75.78–75.79% / 82.58–82.61% /
  70.74% across local and CI runs). Branch coverage has **zero tolerance**: a value 0.01% below the
  baseline fails, while statements/functions/lines keep the documented 0.2-point tolerance.
- `--write-baseline` only ratchets upward: it refuses to lower any committed metric, so the floor
  cannot be weakened to make a red run green.
- A file with 100% statements but low branches is reported (`WARN: low-branch <file>: ...`), with
  `node_modules`, `.next`, `coverage`, `generated`, `__tests__` and declaration/test files excluded.
  Missing or malformed summaries fail with exit 1.
- `frontend/jest.config.ts` raises the secondary global floors to 75/82/70/75 for
  statements/branches/functions/lines.
- Targeted tests were added for the lowest-branch critical files: invitation acceptance (auth
  errors, validation, existing-account mode, caps lock, double submit), the Copilot audit panel and
  task decision drafts (storage failures and memory fallback).
