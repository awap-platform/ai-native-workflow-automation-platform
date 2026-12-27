# Audit and management review records

This directory carries the retained records behind the audit cadence declared in
[iso-27001-isms.md](../iso-27001-isms.md): the quarterly internal audit and the annual management
review.

## Layout

| Path | Purpose |
|---|---|
| `templates/internal-audit-record.md` | Template for a quarterly internal audit record. |
| `templates/management-review.md` | Template for an annual management review record. |
| `records/` | Committed records. One Markdown file per record, named after its id. |

## Cadence and due dates

| Record | Id | Filed by | Owner |
|---|---|---|---|
| Quarterly internal audit | `IA-<year>-Q<n>` | the end of the quarter plus 30 days | Platform Security |
| Annual management review | `MR-<year>` | the end of the year plus 30 days | Engineering Lead |

The automated gate (`scripts/check-audit-records.mjs`) treats a record as current while it is
younger than the cadence window plus the 30 day grace: 120 days for a quarterly internal audit
(90 plus 30) and 395 days for the annual management review (365 plus 30). A record that crosses
that window fails the Docs Drift job on every pull request until a newer record is filed.

## Retention

Audit and management review records, their corrective action tables and the git history of this
directory are retained for seven years from the end of the period they cover. Records are never
edited to remove a finding: a corrective action changes status, and the record keeps its original
statement. The git history of the record is its change log.

## Adding or updating a record

1. Copy the matching file from `templates/` into `records/` and name it after the record id
   (`records/IA-2027-Q1.md`).
2. Fill the front matter: `type`, `id`, `period`, the date field (`audited_at` or `reviewed_at`),
   the acting role (`auditor` or `chair`), `owner` and `status`.
3. Keep every required section. A section that has nothing to report keeps the explicit sentence
   the template names (`No findings recorded.`, `No nonconformities recorded.`,
   `No corrective actions recorded.`, `No actions recorded.`) instead of being deleted.
4. List sampled evidence as bullets that start with a backticked repository path. Use synthetic or
   redacted references only: the validator rejects e-mail addresses and access tokens.
5. Close an action by changing its `Status` cell and the record `status` to `complete` in the pull
   request that delivers it. Never delete the row.
6. Run the gate before pushing:

```sh
node scripts/check-audit-records.mjs
node --test scripts/test/auditRecords.test.mjs
```

The gate exits `0` when every record is complete and current, `1` on a record violation, and `2`
when the ISMS document or a record cannot be read.

## Current records

- [IA-2026-Q4](records/IA-2026-Q4.md): baseline internal audit, filed 2026-12-20.
- [MR-2026](records/MR-2026.md): annual management review, filed 2026-12-20.
