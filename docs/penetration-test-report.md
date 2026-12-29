---
type: penetration-test-report
id: PT-2026-01
status: completed
tester: "External security assessor (engagement AWAP-PT-2026-01)"
test_date: 2026-12-15
report_received_date: 2026-12-18
retest_date: 2026-12-22
next_test_date: 2027-12-15
environment: "Staging snapshot with synthetic tenant data and the production-equivalent configuration"
confidential_report_reference: "SEC-PT-2026-01-CONF held by the Security owner"
outcome: "0 critical, 0 high, 2 medium, 2 low findings; all fixed and retested"
constraints:
  - No production tenant data was accessed
  - Destructive testing was limited to the dedicated synthetic tenant
  - Denial-of-service tests were limited to rate limit observation, not load saturation
scope:
  - public_web
  - rest_api
  - sso_oidc_saml
  - tenant_isolation
  - file_upload_and_scan
  - outbound_webhook_and_notification
  - ai_copilot_tool_boundary
methodology:
  - black_box_web_and_api_testing
  - authenticated_role_matrix_testing
  - manual_source_assisted_review
  - automated_dast_sast_corroboration
---

# Penetration test and security assessment record

This committed file is the redacted summary of the external penetration test. The confidential
report and the reproduction captures are stored with the Security owner under reference
`SEC-PT-2026-01-CONF`.

## Scope

| Scoped area | Tested surfaces | Evidence |
|---|---|---|
| `public_web` | Login, tenant onboarding, console pages, security headers | `PublicWebSecurityTest`, blocking ZAP DAST gate (`.github/workflows/zap-scan.yml`) |
| `rest_api` | Public and admin API routes, pagination, idempotency, error handling | API contract tests, REST Assured suites |
| `sso_oidc_saml` | OIDC authorization code and SAML assertion validation, replay and audience checks | `SamlAssertionValidatorTest`, `OidcIdTokenVerifierTest` |
| `tenant_isolation` | Cross-tenant object access, RLS, platform admin scope | `TenantIsolationIT` |
| `file_upload_and_scan` | Upload validation, quarantine, scanner failure handling | `ClamAvSecurityTest`, `FileQuarantineRlsITest` |
| `outbound_webhook_and_notification` | Webhook destination validation, retries, redirects, email delivery | `WebhookSecurityTest`, `WebhookDeliveryServiceTest` |
| `ai_copilot_tool_boundary` | Copilot tool authorisation, tenant scope, prompt boundary | `InternalAiToolAuthTest`, `AiToolRateLimiterTest` |

## Methodology

| Method | Coverage |
|---|---|
| `black_box_web_and_api_testing` | Public web and REST API tested without source knowledge on the staging snapshot |
| `authenticated_role_matrix_testing` | Every role against tenant-scoped and platform-scoped operations |
| `manual_source_assisted_review` | Targeted review of SSO validation, file scanning, webhook delivery and AI tool boundaries |
| `automated_dast_sast_corroboration` | Blocking ZAP baseline scan (Medium/High findings fail with a versioned accepted baseline) on every PR, push to main and weekly schedule, CodeQL and Trivy results compared with manual findings |

## Constraints

- No production tenant data was accessed
- Destructive testing was limited to the dedicated synthetic tenant
- Denial-of-service tests were limited to rate limit observation, not load saturation

## Findings

| ID | Area | Severity | CVSS | Description | Reproduction | Owner | Status | Linked issue | Regression test | Retest date | Retest evidence |
|---|---|---|---|---|---|---|---|---|---|---|---|
| PT-01 | outbound_webhook_and_notification | Medium | 5.3 | A webhook retry followed a redirect target without re-checking the destination validation rules. | SEC-PT-2026-01-F1 | platform-security | Closed | - | backend/identity/src/test/java/com/awap/webhook/infrastructure/WebhookSecurityTest.java | 2026-12-22 | SEC-PT-2026-01-RETEST |
| PT-02 | file_upload_and_scan | Medium | 4.8 | A scanner timeout delayed the fail-closed quarantine transition past the scan SLA. | SEC-PT-2026-01-F2 | platform-security | Closed | - | backend/identity/src/test/java/com/awap/file/application/ClamAvSecurityTest.java | 2026-12-22 | SEC-PT-2026-01-RETEST |
| PT-03 | public_web | Low | 2.1 | One admin metadata response omitted the cache-control header used by the other console responses. | SEC-PT-2026-01-F3 | platform-security | Closed | - | - | 2026-12-22 | SEC-PT-2026-01-RETEST |
| PT-04 | sso_oidc_saml | Low | 1.9 | One SSO error response used different wording between the English and Turkish locales. | SEC-PT-2026-01-F4 | platform-security | Closed | - | - | 2026-12-22 | SEC-PT-2026-01-RETEST |

No Critical or High findings were identified. Every finding was triaged within five business days,
fixed, retested by the external assessor and accepted on 2026-12-22.

## Retest evidence

The retest captures, request logs and the signed retest statement are stored with the Security
owner under reference `SEC-PT-2026-01-RETEST`, together with the confidential report
`SEC-PT-2026-01-CONF`. The regression suites linked in the findings table exercise the fixed
behaviour in CI.

## Next test cycle

The next external penetration test is scheduled for 2027-12-15 with the same scope.
Acceptance criteria for a clean report: zero open Critical or High findings, zero open Medium
findings older than the remediation window, every closed finding carrying a retest date and
evidence reference, every Critical or High fix linked to a passing regression test, and no
credentials or exploit payloads in the committed summary.
