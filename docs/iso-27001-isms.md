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

## Annex A control mapping (summary)

| Control family | Implementation reference | Verification |
|---|---|---|
| A.5 Policies | This document, `CLAUDE.md`, `docs/repository-governance.md` | `scripts/check-docs-drift.mjs` |
| A.6 Organisation | Role model and ownership: `docs/role-model.md` | `AdminConsoleControllerWebMvcTest` |
| A.8 Asset management | Data inventory: `docs/data-processing-inventory.md`, SBOM: `docs/sbom.md` | `scripts/check-compliance.sh`, `scripts/sbom/sbom.mjs` |
| A.9 Access control | JWT lifecycle, RBAC, tenant RLS, SSO: `docs/sso.md`, `docs/session-lifecycle.md` | `ModularArchitectureTest`, `TenantIsolationIT`, `Sso*Test` |
| A.10 Cryptography | Argon2id password hashing, HMAC webhooks, TLS, backup encryption | `MigratingPasswordEncoderTest`, `EmailChannelAdapterTest` |
| A.12 Operations security | `docs/operations-runbook.md`, `docs/incident-response-runbook.md` | CI gates, runbook reviews |
| A.12.3 Backup | `infra/k8s/base/pg-backup-cronjob.yaml`, `scripts/restore-drill.sh`, `docs/dr-runbook.md` | `.github/workflows/restore-drill.yml` |
| A.13 Communications | Notification channels and retries: `docs/notification-providers.md` | `Notification*Test`, `SlackChannelAdapterTest`, `TeamsChannelAdapterTest` |
| A.13.1 Network security | CSP, CORS allowlist, SSRF guard, network policies | `zap-scan.yml`, `check-secrets.sh`, `docs/csp.md` |
| A.14 System development | SDLC gates, code review, secret scanning, dependency scan | `.github/workflows/ci.yml`, `codeql.yml`, `scan-staged-secrets.test.mjs` |
| A.14.2 Security testing | Penetration test record: `docs/penetration-test-report.md`, nightly ZAP scan | `.github/workflows/zap-scan.yml` |
| A.16 Incident management | `docs/incident-response-runbook.md` (Sev1/Sev2/Sev3, on-call, SLA notification) | Tabletop exercise record |
| A.17 Business continuity | `docs/dr-runbook.md`, RPO ≤ 15 min / RTO ≤ 4 h targets | `scripts/restore-drill.sh`, `.github/workflows/restore-drill.yml` |
| A.18 Compliance | `docs/compliance-inventory.md`, `docs/data-processing-inventory.md`, `docs/dpa-template.md` | `scripts/check-compliance.sh` |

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
| R5 | Penetration-test open findings | Tracked in `docs/penetration-test-report.md` with retest date | Security | Quarterly |

## Document control

- Owner: Platform Security; Reviewer: Engineering Lead; Approver: Management.
- Review cycle: annual or on material architecture change.
- Related: [compliance-inventory.md](compliance-inventory.md),
  [data-processing-inventory.md](data-processing-inventory.md),
  [incident-response-runbook.md](incident-response-runbook.md), [dr-runbook.md](dr-runbook.md).
