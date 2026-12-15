# Data Processing Agreement (DPA) template

> Template for execution with customers; legal review is required before signature.

## 1. Parties

- **Controller:** the customer identified in the order form.
- **Processor:** the AWAP platform operator identified in the order form.

## 2. Subject matter and duration

Processing covers the provision of the AWAP workflow automation platform for the duration of the
customer subscription plus the documented retention windows in
[data-processing-inventory.md](data-processing-inventory.md).

## 3. Nature and purpose of processing

Hosted workflow execution, task/approval management, notifications, document storage, analytics and
optional AI assistant features, as configured by the controller.

## 4. Categories of data subjects and personal data

Employees/contractors of the controller as end users (identity data), and data subjects whose data
is entered into forms/workflows by the controller (as described in the data inventory).

## 5. Processor obligations

- Process personal data only on documented instructions from the controller.
- Implement appropriate technical and organisational measures: tenant isolation via PostgreSQL RLS,
  Argon2id password hashing, TLS, encrypted backups, least-privilege RBAC, immutable audit logs,
  secret management with Vault/External Secrets, annual penetration testing.
- Assist the controller with data-subject requests (access, rectification, erasure) within the
  contractual SLA; support the right to be forgotten path documented in the inventory.
- Notify the controller of a personal-data breach without undue delay (target: 24 hours) and
  assist with regulatory notification.
- Engage sub-processors only with prior written authorisation; maintain the sub-processor list
  (cloud infrastructure, e-mail/SMS/push delivery providers, identity providers chosen by the
  controller).

## 6. Security incidents

Security incidents are handled under [incident-response-runbook.md](incident-response-runbook.md);
 Sev1 incidents notify the controller within the SLA response tier (15 minutes).

## 7. Deletion and return

On termination the processor deletes or returns personal data within 30 days, except where law
requires retention. Backups expire on their 90-day schedule and are not restored into serving
clusters after the erasure window.

## 8. Audits

The controller may audit compliance annually, or request the latest ISO 27001 ISMS record
([iso-27001-isms.md](iso-27001-isms.md)), penetration-test summary
([penetration-test-report.md](penetration-test-report.md)) and SBOM ([sbom.md](sbom.md)).

## 9. Transfers

Cross-border transfers are governed by the location of hosting and DR regions recorded in the order
form and the applicable transfer mechanism (SCCs where required).

## Annexes

- Annex A — Processing details (categories, retention) → [data-processing-inventory.md](data-processing-inventory.md)
- Annex B — Technical and organisational measures → [compliance-inventory.md](compliance-inventory.md)
