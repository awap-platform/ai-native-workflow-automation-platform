# Internal UAT dry run

- Generated: 2027-01-02T14:10:00.506Z
- Commit: `9dadf722351cc84c17b5dbcc9717b29d9b1ce9da`
- Scope: internal dry run only (no customer participation, no SUS, no release approval)
- Participants: 5 internal role aliases
- Sessions: 50
- Tenant-isolation probe: 2/2 passed
- Findings raised: 0

## Per task

| Task | Scenario | Passed | Slowest session (s) |
|---|---|---|---|
| UAT-01 | Sign in and reach the inbox | 5/5 | 1 |
| UAT-02 | Decide a task (approve with a comment) | 5/5 | 1 |
| UAT-03 | Complete a decision with the keyboard only | 5/5 | 0.8 |
| UAT-04 | Start a published workflow from the catalogue | 5/5 | 0.8 |
| UAT-05 | Investigate an instance's timeline, logs and saga | 5/5 | 0.8 |
| UAT-06 | Upload a document and follow the scan to promoted | 5/5 | 0.7 |
| UAT-07 | Manage identity: role change and audit trail | 5/5 | 1.9 |
| UAT-08 | Read analytics and drill into a metric | 5/5 | 1.5 |
| UAT-09 | Ask the Copilot and read its citations | 5/5 | 1 |
| UAT-10 | Use the product degraded: 200% zoom without horizontal scroll | 5/5 | 5.3 |

## Observations and defects

No blocking usability defect was observed during the dry run.

## Failed sessions

None.

The customer panel gate (`pnpm uat:check`) stays red until real external participants provide consent and SUS.
