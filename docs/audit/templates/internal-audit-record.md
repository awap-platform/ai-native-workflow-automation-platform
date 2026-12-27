---
type: internal-audit
id: IA-<year>-Q<quarter>
period: <year>-Q<quarter>
audited_at: <YYYY-MM-DD>
auditor: <role or team that performed the audit>
owner: <role that retains this record>
status: open-actions
---

# Internal audit record <id>

One paragraph on what this audit covers and how the record status changes as actions close.

## Scope

The systems, control families and repositories in scope, and what is explicitly out of scope.

## Criteria

The standard, policy and internal documents the audit measured against.

## Auditor

The role or team that performed the audit and whether it was a self-assessment or an independent
audit. Name roles, never people, and never include contact details.

## Evidence sampled

One bullet per piece of evidence, starting with a backticked repository path. The validator
checks that every path resolves.

- `docs/iso-27001-isms.md` - what was checked in this document.

## Findings

At least one finding row, or the exact sentence `No findings recorded.` on its own line.
Every open or accepted finding links a tracking issue (`#<number>`); a closed finding may use `-`.

| ID | Finding | Severity | Status | Issue |
|---|---|---|---|---|
| F1 | One sentence statement of the finding. | medium | open | #123 |

Severity is `low`, `medium` or `high`. Status is `open`, `closed` or `accepted`.

## Nonconformities

At least one nonconformity row, or the exact sentence `No nonconformities recorded.` on its own
line. `Finding` references an ID from the Findings table, or `-` when the nonconformity was raised
without a finding.

| ID | Nonconformity | Finding | Status |
|---|---|---|---|
| NC1 | The requirement that was not met. | F1 | open |

## Corrective actions

At least one corrective action row, or the exact sentence `No corrective actions recorded.` on its
own line. Every row needs an owner, an ISO due date and, while open, a tracking issue. An open
nonconformity needs at least one open corrective action, and a record with `status: complete` has
no open corrective action.

| ID | Corrective action | Nonconformity | Owner | Due date | Status | Issue |
|---|---|---|---|---|---|---|
| CA1 | What will be done to close the nonconformity. | NC1 | platform-security | 2027-01-31 | open | #124 |

## Sign-off

| Role | Decision | Date |
|---|---|---|
| <auditor role> | Record complete, corrective actions tracked | <YYYY-MM-DD> |
| <reviewer role> | Corrective plan approved | <YYYY-MM-DD> |
