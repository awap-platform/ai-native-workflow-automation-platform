---
type: management-review
id: MR-<year>
period: <year>
reviewed_at: <YYYY-MM-DD>
chair: <role that chaired the review>
owner: <role that retains this record>
status: open-actions
---

# Management review record <id>

One paragraph on what was reviewed and how the record status changes as actions close.

## Inputs

Every input below is required by the validator and needs a short factual description. Do not leave
a bold label without content.

- **Findings:** the audit findings reviewed, with the record that carries them.
- **Incidents:** incidents and near misses in the period, or an explicit statement that none were recorded.
- **Drills:** restore, failover and DR drill results reviewed.
- **Access review:** the access review evidence reviewed and its gaps.
- **Risk register:** the risk register entries reviewed and any change to them.

## Decisions

What management decided, as a numbered list. State the date of the decision when it matters.

1. Decision statement.

## Actions

At least one action row, or the exact sentence `No actions recorded.` on its own line. Every row
needs an owner, an ISO due date and, while open, a tracking issue. A record with `status: complete`
has no open action.

| ID | Action | Owner | Due date | Status | Issue |
|---|---|---|---|---|---|
| A1 | What will be done, by whom and by when. | platform-security | 2027-01-31 | open | #123 |

## Sign-off

| Role | Decision | Date |
|---|---|---|
| <chair role> | Decisions recorded, actions assigned | <YYYY-MM-DD> |
| <owner role> | Record filed and retained | <YYYY-MM-DD> |
