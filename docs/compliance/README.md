# ISO 27001 control checklist

`iso27001-controls.yaml` is the single source of truth for the status of the AWAP Annex A controls.
It is validated by `scripts/check-iso-controls.mjs`, which runs in the `Docs Drift` job and also
proves that the family summary in [iso-27001-isms.md](../iso-27001-isms.md) still matches the file.

## What an entry carries

| Field | Meaning |
|---|---|
| `id` | Annex A control id, for example `A.5.1` or `A.8.15`. Unique. |
| `title` | The control title from ISO/IEC 27001:2022 Annex A. |
| `status` | One of `Implemented`, `Partial`, `Planned`, `Inherited`. |
| `implementation` | Repository-relative path to the artefact that implements the control, or `-`. |
| `evidence` | Repository-relative path to the test or script that proves it, or `-`. |
| `owner` | The role accountable for the control. Roles only, never a person. |
| `issue` | Tracking issue for an open gap (`#123`). Required for `Partial`, optional for `Planned`. |
| `inherited_from` | Required for `Inherited`; names the party that owns the control (cloud provider data centre). |

## Status rules

- **Implemented**: `implementation` and `evidence` are both real files, and `evidence` must be a
  test (`/test/`, `*Test.java`, `*IT.java`, `*.test.mjs`, or anything under `scripts/`). An
  Implemented row must not carry an issue.
- **Partial**: `implementation` exists and `issue` links an open tracking issue. An evidence path is
  optional but must resolve when present.
- **Planned**: no repository artefact yet; `implementation` and `evidence` are `-`. An issue is
  optional and must be open when present.
- **Inherited**: the control is owned by the cloud provider (see the ISMS scope statement);
  `inherited_from` is required.

Paths are repository-relative. An absolute path, a parent traversal or a URL is rejected so the
checklist can never cite customer or personal data outside the repository.

## Updating the checklist

1. Edit `iso27001-controls.yaml`: set the status, paths, owner and issue of each control you change.
2. Regenerate the summary block in `docs/iso-27001-isms.md`:

```sh
node scripts/check-iso-controls.mjs --render
```

3. Run the gate and its tests before pushing:

```sh
node scripts/check-iso-controls.mjs
node --test scripts/test/isoChecklist.test.mjs
```

The gate exits `0` when the checklist is valid and the summary matches, `1` on a control or parity
finding, and `2` when the checklist or the ISMS document cannot be read or is not valid YAML.

## Adding a new checklist field

The schema version is the `schema: 1` key. A field that is not listed in the table above fails the
gate with `unknown field` instead of being silently ignored, so bump the schema and extend
`scripts/lib/iso-controls.mjs` together with the tests when the shape changes.

## KVKK/GDPR compliance audit record

`kvkk-gdpr-audit.md` is the compliance audit record for the processing inventory in
[data-processing-inventory.md](../data-processing-inventory.md). It carries the sub-processor list
and the open gaps in its front matter, plus the required sections (scope, inventory verification,
legal basis, retention verification, access logs and masking, deletion and anonymisation,
sub-processors, transfers, open gaps, the data subject request workflow and the review).

`scripts/check-kvkk-audit.mjs` validates both files together:

- every processing inventory row needs a legal basis (a GDPR article or a KVKK clause), a retention
  entry and at least one evidence token: a backticked repository path, a backticked dotted
  configuration key present in `backend/identity/src/main/resources/application.yml`, or a tracking
  issue (`#123`);
- every configured provider under `awap.notification.providers`, `awap.ai.openai` and
  `awap.knowledge.embedding` must appear in the `sub_processors` list with a provider, purpose and
  transfer mechanism;
- every gap needs a statement and a tracking issue, and the `status` must match whether gaps are
  open;
- the record must not contain an e-mail address or an access token, and its `reviewed_at` date must
  stay inside `review_cycle_days`.

Changing the cycle, adding a section or closing a gap is the same pull request that changes the
inventory or the code it describes; run the gate and its suite before pushing:

```sh
node scripts/check-kvkk-audit.mjs
node --test scripts/test/kvkkInventory.test.mjs
```

## Data subject requests

`GET/POST /api/v1/admin/data-subject-requests` (and `/{requestId}/verify`, `/{requestId}/execute`)
implement the workflow documented in `kvkk-gdpr-audit.md` (issue 651). The request lifecycle is
`REQUESTED -> VERIFIED -> IN_PROGRESS -> COMPLETED`, with `PARTIAL_FAILURE` when a table step fails
and the run is resumed on the next execution. Every step is recorded once in
`data_subject_request_steps`, and a completed request answers a repeated execution with its existing
`erasure_evidence` row. Access rules: `USER_MANAGE` plus `TENANT_ADMIN` or `SYSTEM_ADMIN`; a foreign
tenant requires `SYSTEM_ADMIN`; the subject can never verify its own request; mutations are rate
limited per actor (`awap.privacy.rate-limit.*`) and require the CSRF cookie token.

## Tenant deletion

`POST /api/v1/platform/tenant-deletions/{tenantId}`, `POST .../{tenantId}/confirm` and
`GET .../{tenantId}` implement tenant-level hard delete and anonymisation (issue 652). Only a
`SYSTEM_ADMIN` passes the service role check, and the endpoints also require `USER_MANAGE` and the
CSRF cookie token. A request flips the tenant to `PENDING_DELETION` (login answers
`AWAP-IDN-0028` from that moment), opens a cooling-off window
(`awap.privacy.tenant-deletion.cooling-off-hours`, default 24) and returns a one-time confirmation
token whose digest is the only stored form. Confirmation needs the matching token and the elapsed
window, then runs the resumable `TenantPurgeWorker` inline; the `TenantPurgeScheduler` pass runs
confirmed requests every `awap.privacy.tenant-deletion.worker-interval-ms` (default 60 seconds). The purge records a
step per action: sessions revoked, every tenant table in dependency order through the guarded
definer function `awap_purge_tenant_table`, every object version under the tenant prefix in the
promoted and quarantine buckets, and the anonymised tenant row (`deleted-<id>`, `Deleted tenant`,
inactive, with the plan and timestamps kept as the minimum record). One immutable
`tenant_deletion_evidence` row holds the counts. The append-only `erasure_evidence` and the
deletion bookkeeping are retained; `MinioTenantObjectStore` aborts a step on any listing or
removal error so a partial cleanup is never reported as done. Set
`awap.privacy.tenant-deletion.worker-enabled=false` to run the purge only inline.
