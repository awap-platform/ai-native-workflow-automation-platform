# CI gate contract

Every security and quality gate in this repository follows one contract, so "the check did not run"
can never look like "the check passed" (issue #426).

## Exit codes

| Code | Meaning | Build |
| --- | --- | --- |
| `0` | the gate evaluated its input and found nothing | green |
| `1` | the gate evaluated its input and found a problem | red |
| `2` | the gate **could not evaluate** (missing, empty, truncated or unexpected input, crashed scanner) | red |

`scripts/ci/run-gate.mjs` runs a gate and enforces the mapping:

```bash
node scripts/ci/run-gate.mjs --retries 1 -- node scripts/trivy-regression-report.mjs \
  --input trivy-results.json --fail-on CRITICAL,HIGH
```

- a signal or an unexpected status is treated as `2`, never as `0`;
- `2` is retried once (`--retries 1`) so a flaky download does not block a merge;
- `1` is never retried — that is a real finding.

## Rules per gate

Every gate below is invoked through the wrapper in CI, so the mapping is decided in one place
(issue #525). `scripts/lib/gate-exit.mjs` carries the shared classification — a missing, empty or
unparsable input raises `GateInputError`, which the script turns into exit `2` with a one-line
reason on stderr.

| Script | Input | `0` | `1` | `2` |
| --- | --- | --- | --- | --- |
| `scripts/check-changed-line-coverage.mjs` | JaCoCo XML per module + a git diff (or `--diff`) | no changed executable line is uncovered | an uncovered changed line | report missing, empty, not JaCoCo, no source files, or the base ref cannot be diffed |
| `scripts/check-capability-matrix.mjs` | `## Capability status` tables in the AI docs | every row is well formed, Implemented rows link a test, Partial/Planned rows link an issue | an invalid row, id, status or evidence link, or a closed tracking issue when issue state is supplied (`--issues` or `--live`) | the document is missing or empty, has no table, or the table lacks a required column |
| `scripts/check-release-policy.mjs` | `canary-policy.json`, the flag registry, the overlays, the runbooks | all four agree | a stage, threshold, expired flag, missing overlay flag or runbook anchor | a file is missing or empty, the policy is not JSON, or it is not an object |
| `scripts/check-canary-evidence.mjs` | the committed drill record + `canary-policy.json` | every T/U row is PASS and the RTO is inside the budget | a rejected row, stage breach, policy drift or cross-tenant response | the record or the policy is missing, empty, not JSON, or lacks `stages`/`rollback` |
| `scripts/check-kvkk-audit.mjs` | `docs/data-processing-inventory.md`, `docs/compliance/kvkk-gdpr-audit.md`, `application.yml` | every inventory row has a legal basis, retention and resolvable evidence, the audit record is complete and current, and every configured provider is listed | a missing legal basis or retention, dead evidence path, unknown configuration key, gap without an issue, missing sub-processor, personal data in the record, or a review that left its cycle | the inventory, the audit record or application.yml is missing, empty, unparsable, lacks the inventory table or a required column |
| `scripts/check-iso-controls.mjs` | `docs/compliance/iso27001-controls.yaml` + the ISMS summary block | every control row is valid and the summary matches the source | an unknown status, dead or unsafe path, Implemented row without test evidence, Partial row without a tracking issue, a closed tracking issue when issue state is supplied (`--issues` or `--live`), or a drifted summary | the checklist or the ISMS document is missing, empty, not valid YAML or has no controls/families |
| `scripts/check-audit-records.mjs` | `docs/audit/records/*.md` + `docs/iso-27001-isms.md` | every record is complete and each declared cadence has a current record | a missing section, dead evidence path, open finding without an owner, due date or issue, or a record older than its cadence window | the ISMS document or a record cannot be read |
| `scripts/sbom/sbom.mjs validate` / `merge` | CycloneDX BOMs per layer | every BOM is structurally valid | — | a BOM is missing, empty, not JSON, or not CycloneDX |
| `scripts/sbom/sbom.mjs licenses` | the merged BOM + the license policy | no denied license | a denied license | the BOM or the policy cannot be read |
| `scripts/ci/check-sbom-completeness.mjs` | the merged BOM + an inventory generated from `backend/pom.xml` and the Dockerfile `FROM` stages | every reactor module and every layer is present | a module or a layer is missing, or an allowlist entry is expired | the BOM or the expectation is missing, empty, not JSON, has no `components`/`modules` |
| `scripts/trivy-regression-report.mjs` | merged Trivy JSON | no finding at or above `--fail-on` | a matching CVE | report missing, empty, truncated, or `Results` absent/empty |
| `scripts/zap-gate.mjs` | ZAP JSON report + `.github/zap/accepted-findings.json` | no new High or Medium finding and no expired or malformed baseline entry | a new High or Medium finding, an expired or malformed baseline entry, or a baseline match violation | report or baseline missing, empty, not JSON, lacks a site array or has an unknown risk level |

The four negative fixtures per script (missing, empty, malformed, wrong schema) live in
`scripts/test/gate-contract.test.mjs` and run in the `Observability Checks` job; each script also
keeps its own behavioural suite.

- **Trivy** (`scripts/trivy-regression-report.mjs`): the report must exist, parse, carry an array
  `Results` with **at least one entry**, and the workflow requires both the SBOM and filesystem
  reports to be non-empty before merging them. An empty `Results` array is exit `2`
  (`--allow-empty-results true` exists for the rare intentional case and is not used in CI).
- **ZAP** (`scripts/zap-gate.mjs`): the ZAP baseline scan runs on every PR, push to main and the
  weekly schedule against the Docker Compose stack with bounded timeouts, and fails the merge gate
  on any new High or Medium finding. Accepted findings live in
  `.github/zap/accepted-findings.json` with owner, reason and expiry; an expired or malformed entry
  fails the gate, and the report, summary and tested URL list are uploaded unconditionally with
  unconditional teardown. The job name `ZAP Scan` is a required branch-protection check.
- **Coverage** (`scripts/check-changed-line-coverage.mjs`, baseline/ratchet scripts): an empty or
  mismatched JaCoCo report is `2`; there is a dedicated guard test per consumer.
- **SBOM, OpenAPI, capability matrix, release policy, canary evidence**: same contract; a missing
  input is `2`, not "nothing to check".
- **Branch protection** (`scripts/apply-branch-protection.sh`): every workflow job must be either a
  required check or explicitly listed as an allowed non-required job, and the drift workflow verifies
  the live protection against `settings/branch-protection.json`.

## Maven retries (HTTP 429 from Maven Central)

Maven Central answers `429` to bursts from shared CI egress IPs. Every Maven invocation in every
workflow (`ci`, `chaos`, `nightly`, `nvd-refresh`, `release`) and in the images goes through one
wrapper, so the policy is identical everywhere:

```bash
scripts/maven-retry.sh --attempts 6 --budget 900 -- mvn -B verify
```

- exponential backoff with +/-25% jitter, 10s base, 180s per-attempt cap, `Retry-After` from the
  response wins over the computed delay;
- 10 attempts and a 1800s total budget by default (`--attempts`, `--budget`, `--base-delay`,
  `--max-delay`, or the `MAVEN_RETRY_*` environment variables). The defaults cover the 15-20 minute
  throttling windows Maven Central has been answering with, which a 6-attempt/900s policy could not;
- **only** `429`, `5xx` and transport failures are retried. A compile error, a failing test or any
  other `4xx` fails on the first attempt, so retries can never hide a real problem, and the exit code
  is always the command's own, which keeps the gate contract above intact;
- the wrapper writes its own progress to stderr, so command substitution
  (`$(scripts/maven-retry.sh -- mvn -q help:evaluate -DforceStdout)`) still returns only the value.

`MAVEN_MIRROR_URL` points every wrapped build at a mirror/proxy: the wrapper generates a temporary
`settings.xml` with `<mirrorOf>*</mirrorOf>` and passes it with `-s`, unless the command already
carries its own `-s`/`--settings`. `backend/Dockerfile` reuses the same wrapper and keeps a BuildKit
cache mount on `/root/.m2`, so a cold cache no longer downloads everything in one burst.

Diagnosing a persistent 429: the wrapper logs the attempt, the matched signature and the delay. If
all six attempts hit the throttle, the repository is being throttled for longer than the budget —
set `MAVEN_MIRROR_URL` to a caching proxy for that run rather than raising `--attempts`. A failure
that mentions `status code: 429` on one artifact and then succeeds on retry is throttling; a
`status code: 404` or a checksum mismatch is not retried by design.

The wrapper's contract is covered by `scripts/test/maven-retry.test.mjs` (fake `mvn` binaries:
retryable and non-retryable failures, attempt cap, budget, `Retry-After`, mirror injection, stdout
passthrough), which runs in the `Backend` job on every PR.

## Fork pull requests

GitHub does not pass repository secrets to fork-triggered workflows, so the required
`Code Quality` and `Dependency Scan` checks fail closed on a pull request from a fork instead of
silently skipping the scan. Fork contributions are adopted into an in-repository branch with
`node scripts/adopt-fork-pr.mjs <pr-number>` before merge, which reruns every required check with
the repository secrets; see [repository governance](repository-governance.md#external-pull-requests-from-forks).

## Tests

`scripts/test/security-gates.test.mjs` covers T27-N01 … T27-N05 (missing, empty, no `Results`,
`Results: []`, truncated), the non-array `Results` case, a clean report, a HIGH finding, the wrapper
mapping and retry behaviour, and the workflow policy:

- `scripts/ci/check-workflow-safety.mjs` fails when a security step or security job carries
  `continue-on-error: true`. Operational follow-ups inside a security job (opening or closing the
  repeated-failure issue) stay best-effort and are matched by name, not by accident.

Both run in the `Vulnerability Scan` job before the gate, so a change to the contract is verified on
the same PR that changes it.

`scripts/test/securityGates.test.mjs` (issue #742) asserts that every security context (CodeQL,
Code Quality, Vulnerability Scan, Secret Scan, Dependency Scan and ZAP Scan) is required by the
committed branch-protection policy, that Trivy fails on a synthetic HIGH finding, that the ZAP gate
rejects High and Medium findings and a tampered accepted baseline, that the ZAP rules file is
mounted, that the Dependency Scan job fails without an NVD API key and that the staged secret
scanner rejects a synthetic staged secret. `scripts/test/check-secrets.test.mjs` proves the
`scripts/check-secrets.sh` plain-text gate on temp repositories: a clean tree passes, a plain-text
YAML secret or Kubernetes `stringData` fails, build output (`node_modules`, `target`) is ignored,
tracked gitleaks findings fail with the file and rule named, untracked build findings pass, and a
missing or malformed gitleaks report fails closed. The `Secret Scan` job runs `check-secrets.sh` and
its test, and the `Vulnerability Scan` job runs `securityGates.test.mjs`.

## Security scan re-validation (issue 742, 2027-01-02)

Inspected on main after the `#741` merge (`6a5e780`):

- Code scanning alerts: 0 open. Secret scanning alerts: 0, with secret scanning and push protection
  enabled and the two GHAS-only features disabled by the reviewed entitlement decision.
- Dependabot alerts: 0 open (29 fixed, 1 auto-dismissed). The three medium alerts named in the issue
  are fixed.
- `sh scripts/check-secrets.sh`: exits 0 on the working tree. The script now matches the CI
  working-tree gitleaks scan (`--no-git --config .gitleaks.toml`), filters findings to
  git-tracked files so local build output cannot fail it, skips vendor and build directories in
  the literal scan, and fails closed when the gitleaks report is missing or malformed.
- Branch protection: `CodeQL` was the only security check missing from the required contexts. It
  is now in `REQUIRED_CHECKS`, the committed policy snapshot and the governance list (27 contexts),
  the live branch protection was applied and `--verify` reports a match.
- The `CodeQL`, `Secret Scan` and `Vulnerability Scan` checks pass on this PR.
