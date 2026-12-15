# Penetration test and security assessment record

## Scope

External penetration test covering the public web application, REST API, authentication (password
and SSO OIDC/SAML), tenant isolation, file upload/scan pipeline, webhook/notification outbound
paths and the AI copilot tool boundary until the Phase 3 enterprise release.

## Test approach

| Area | Method | Evidence / owner |
|---|---|---|
| Web/API black-box | OWASP ZAP full scan (`.github/workflows/zap-scan.yml`) | Weekly CI artifact |
| DAST/SAST | CodeQL (`.github/workflows/codeql.yml`), Trivy image/fs scan, dependency scan | CI gates |
| Manual external test | Third-party penetration test against staging | Test report (confidential, stored with the security owner) |
| SAML/OIDC abuse | Signature wrapping, replay, nonce/state tampering, audience/issuer mismatch | `SamlAssertionValidatorTest`, `OidcIdTokenVerifierTest` |
| Tenant isolation | Cross-tenant IDOR/RLS attempts | `TenantIsolationIT`, `Sso*` tests |

## Status tracking

| ID | Finding | Severity | Status | Retest |
|---|---|---|---|---|
| PT-1 | No external report attached to this repository (confidential deliverable) | Process | Evidence stored with Security owner; CI DAST/SAST gates are the repo-visible proof | Next quarterly cycle |

Findings from any test are triaged within 5 business days; critical/high findings block a release
until fixed and retested. The remediation procedure is the same incident response flow in
[incident-response-runbook.md](incident-response-runbook.md).

## Remediation procedure

1. Reproduce and classify (CVSS + exploitability in the AWAP threat context).
2. Open a tracked issue with an owner and deadline; critical findings block merges and releases.
3. Add a regression test (unit/integration/E2E) that fails without the fix.
4. Retest and record the evidence; update this table and the ISMS risk register.
