# ISO 27001 ISMS documentation

This document is the working Information Security Management System (ISMS) record for the AWAP
platform (Phase 3, enterprise grade). It links each Annex A control family to the implementation
artefact and its automated verification where one exists; gaps are tracked in the risk register.

## Scope

- **In scope:** the AWAP monorepo (backend Java/Spring, Next.js frontend, Python AI layer), the
  Kubernetes manifests under `infra/k8s`, CI workflows under `.github/workflows`, and the operator
  runbooks under `docs/`.
- **Out of scope:** customer-managed IdP infrastructure, cloud provider physical security (covered
  by the provider's own certifications), and customer endpoints.

## Information security objectives

1. Protect tenant data confidentiality and integrity with RLS, encryption in transit/at rest and
   least-privilege authorisation.
2. Keep personal data processing lawful, minimised and time-bounded (KVKK/GDPR).
3. Maintain availability to the stated SLO (99.9% monthly) with tested backup/DR.
4. Detect, respond to and learn from security incidents within the SLA response tiers.

## Annex A control checklist

The machine-readable checklist in [compliance/iso27001-controls.yaml](compliance/iso27001-controls.yaml)
is the single source of truth for the status of each Annex A control. Every entry carries a status,
an implementation reference, an evidence path and an owner; an Implemented control points at an
existing test or script, a Partial control links an open tracking issue. The family summary below is
generated from that file: update the YAML and run `node scripts/check-iso-controls.mjs --render`
(see [compliance/README.md](compliance/README.md)). `scripts/check-iso-controls.mjs` fails the Docs
Drift job when an entry is invalid or when this summary drifts from the source file.

<!-- iso27001-controls:start -->
_Generated from `docs/compliance/iso27001-controls.yaml` by `scripts/check-iso-controls.mjs --render`. Do not edit this table by hand._

| Control family | Controls | Implemented | Partial | Planned | Inherited | Open gaps |
|---|---|---|---|---|---|---|
| A.5 Organisational controls | 37 | 21 | 6 | 10 | 0 | #663, #665 |
| A.6 People controls | 8 | 0 | 1 | 7 | 0 | #663 |
| A.7 Physical controls | 14 | 1 | 0 | 3 | 10 | - |
| A.8 Technological controls | 34 | 27 | 0 | 7 | 0 | - |
| **Total** | **93** | **49** | **7** | **27** | **10** | #663, #665 |
<!-- iso27001-controls:end -->

## Internal audit and management review

- **Cadence:** quarterly internal audit; monthly metric review; annual management review.
- **Audit calendar:** a quarterly internal audit is filed within 30 days of the quarter end (Q1 by
  30 April, Q2 by 30 July, Q3 by 30 October, Q4 by 30 January) and the annual management review
  is filed within 30 days of the year end (by 30 January of the following year). Records live in
  `docs/audit/records/`, one file per record named after its id, from the templates in
  `docs/audit/templates/` (see [audit/README.md](audit/README.md)).
- **Currency rule:** the internal audit gate treats a record as current while it is younger than
  the cadence window plus 30 days of grace, that is 120 days for a quarterly internal audit and
  395 days for the annual management review. A record that crosses that window fails the Docs
  Drift job until a newer record is filed.
- **Retention:** audit and management review records, their findings, corrective actions and the
  git history of `docs/audit/` are retained for seven years from the end of the period the record
  covers. A record is never edited to remove a finding; an action changes status and the record
  keeps its original statement.
- **Inputs:** open Dependabot/CodeQL/Trivy findings, restore-drill evidence, access review export,
  incident log, penetration-test findings and remediation status.
- **Output:** an audit record filed under `docs/audit/records/` and a management review record with
  decisions and owners, plus updated action items in the risk register below.
- **Current records:** [IA-2026-Q4](audit/records/IA-2026-Q4.md) (baseline internal audit) and
  [MR-2026](audit/records/MR-2026.md) (annual management review).
- **Enforcement:** `scripts/check-audit-records.mjs` runs in the Docs Drift job and fails when the
  ISMS declares a cadence without a current record or a record misses a required section, an
  evidence path, an owner, a due date or a tracking issue.

## Risk register (open items)

| ID | Risk | Mitigation | Owner | Review |
|---|---|---|---|---|
| R1 | SAML XML signature wrapping | Duplicate ID rejection, single-assertion and reference binding, signature tests | Security | Quarterly |
| R2 | IdP client secret leakage | Secret references only in DB, env/Vault injection, never logged | Platform | Quarterly |
| R3 | DR target drift (RPO/RTO) | Quarterly restore drill evidence and measured RTO/RPO | Operations | Quarterly |
| R4 | Legal basis/DPA per customer | DPA template and sub-processor inventory maintained | DPO | Annual |
| R5 | Penetration-test open findings | External penetration test AWAP-PT-2026-01 completed 2026-12-15; outcome: 0 critical, 0 high, 2 medium, 2 low findings; all fixed and retested 2026-12-22; tracked in `docs/penetration-test-report.md`; next test 2027-12-15 | Security | Annual |

## Document control

- Owner: Platform Security; Reviewer: Engineering Lead; Approver: Management.
- Review cycle: annual or on material architecture change.
- Related: [compliance-inventory.md](compliance-inventory.md),
  [data-processing-inventory.md](data-processing-inventory.md),
  [incident-response-runbook.md](incident-response-runbook.md), [dr-runbook.md](dr-runbook.md).
