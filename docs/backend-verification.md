# Backend verification record

This record captures a reproducible local full verification of the backend on current `main`
(issue #737). Re-run it on every backend release and after dependency or build changes.

## Environment and commit

- Date: 2026-12-31
- Commit: `8ae88875f10f9325ca41e6d2490f2dffce53f0e6` (`main`)
- Java: OpenJDK 25.0.5.1
- Docker: available (Testcontainers integration tests executed)

## Commands and results

| Command | Result |
|---|---|
| `cd backend && ./mvnw -B clean verify` | `BUILD SUCCESS`, total time 08:59 min |
| `cd backend && ./mvnw -B spotless:check` | `BUILD SUCCESS`, 9.7 s |
| `node scripts/coverage-baseline.mjs --csv awap-identity=backend/identity/target/site/jacoco/jacoco.csv --xml awap-identity=backend/identity/target/site/jacoco/jacoco.xml --csv awap-common=backend/common/target/site/jacoco/jacoco.csv --xml awap-common=backend/common/target/site/jacoco/jacoco.xml --document docs/coverage-baseline.md --check` | `Coverage baseline matches docs/coverage-baseline.md.` |
| `node scripts/module-dependency-graph.mjs --check` | exit 0 with the recorded baseline cycle group |
| `node --test scripts/test/check-jacoco-report.test.mjs scripts/test/check-changed-line-coverage.test.mjs scripts/test/coverage-baseline.test.mjs scripts/test/module-dependency-graph.test.mjs` | 36 pass, 0 fail |

## Module and test summary

- Reactor: `AWAP Backend` SUCCESS, `AWAP Common` SUCCESS (12.987 s), `AWAP Identity` SUCCESS
  (08:44 min).
- Surefire: 475 test classes, 3475 tests, 0 failures, 0 errors, 5 skipped.
- Failsafe: 29 test classes, 111 tests, 0 failures, 0 errors, 1 skipped.
- Skipped (6 tests, all conditional on a locally available MinIO image; the fake adapter unit
  tests cover the same branches): 4 in `MinioFileObjectStoreITest`, 1 in
  `MinioBackupBucketITest`, 1 in `TenantObjectCleanupIT`.
- JaCoCo: `All coverage checks have been met.` for the identity bundle; the committed
  `docs/coverage-baseline.md` already equals the generated output, so it was not regenerated.
- ArchUnit architecture tests ran inside the identity test phase.
- Tree state: `git status --porcelain` is empty after the run; build output stays under ignored
  `target/` directories.

## Guard failure proofs

The verification gates are pinned by the existing guard suites, which pass locally and include the
negative fixtures required by the issue: an empty or missing JaCoCo report fails
`check-jacoco-report` (exit 2), an uncovered changed line fails `check-changed-line-coverage`,
a stale baseline fails `coverage-baseline --check`, and a new module cycle fails
`module-dependency-graph --check`. The mutation job (`Backend mutation`) remains a separate CI gate
and runs the scoped PIT profile per change set.
