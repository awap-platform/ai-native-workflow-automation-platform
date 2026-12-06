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

- **Trivy** (`scripts/trivy-regression-report.mjs`): the report must exist, parse, carry an array
  `Results` with **at least one entry**, and the workflow requires both the SBOM and filesystem
  reports to be non-empty before merging them. An empty `Results` array is exit `2`
  (`--allow-empty-results true` exists for the rare intentional case and is not used in CI).
- **Coverage** (`scripts/check-changed-line-coverage.mjs`, baseline/ratchet scripts): an empty or
  mismatched JaCoCo report is `2`; there is a dedicated guard test per consumer.
- **SBOM, OpenAPI, capability matrix, release policy, canary evidence**: same contract; a missing
  input is `2`, not "nothing to check".
- **Branch protection** (`scripts/apply-branch-protection.sh`): every workflow job must be either a
  required check or explicitly listed as an allowed non-required job, and the drift workflow verifies
  the live protection against `settings/branch-protection.json`.

## Tests

`scripts/test/security-gates.test.mjs` covers T27-N01 … T27-N05 (missing, empty, no `Results`,
`Results: []`, truncated), the non-array `Results` case, a clean report, a HIGH finding, the wrapper
mapping and retry behaviour, and the workflow policy:

- `scripts/ci/check-workflow-safety.mjs` fails when a security step or security job carries
  `continue-on-error: true`. Operational follow-ups inside a security job (opening or closing the
  repeated-failure issue) stay best-effort and are matched by name, not by accident.

Both run in the `Vulnerability Scan` job before the gate, so a change to the contract is verified on
the same PR that changes it.
