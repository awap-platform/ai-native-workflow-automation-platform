# Public tenant onboarding

`POST /api/v1/tenants` is unauthenticated: anybody can ask for a workspace. Issue #424 turned that
from "instant tenant plus usable admin account" into a small, throttled funnel.

## The funnel

| Step | Endpoint | Result |
| --- | --- | --- |
| 1. Request | `POST /api/v1/tenants` | `202` with `status: PENDING_VERIFICATION`, tenant row with FREE quotas |
| 2. Verify | `GET /api/v1/tenants/signup/verify?token=…` | `200` with the activated tenant |
| 3. Resend | `POST /api/v1/tenants/signup/resend` | `202`, at most once per minute per address |
| 4. Sign in | `POST /api/v1/auth/login` | `403 AWAP-IDN-0011` (`TENANT_NOT_VERIFIED`) until step 2 |

Access tokens are issued only after the address is proven, so a signup with somebody else's e-mail
creates a workspace nobody can enter.

## Rules enforced at request time

- **Slug** — `^[a-z0-9](?:[a-z0-9-]{1,38})[a-z0-9]$`, 3–40 characters, and not in the reserved list
  (`admin`, `api`, `app`, `www`, `internal`, `static`, `assets`, `support`, `billing`, `awap`,
  `status`, `docs`, `login`, `signup`, …). Reserved slug is `400 AWAP-IDN-0010`, a malformed one
  `400 AWAP-IDN-0009`.
- **E-mail** — disposable domains are refused (`400`), and a duplicate slug answers with a generic
  `409` that never confirms whether the tenant exists.
- **Budgets** — per IP 3 per hour plus a 5 per 10 minutes burst; per address 1 per day; resend 1 per
  minute. Over budget: `429` with `Retry-After`. Redis unavailable: `503` (fail closed).
- **Proof of work** — optional (`TENANT_SIGNUP_PROOF_OF_WORK=true`), off by default. The client sends
  `X-Awap-Signup-Proof: <nonce>` where `sha256(nonce + ":" + email)` has `difficulty-bits` leading
  zeros.

## Verification tokens

32 random bytes, base64url encoded, stored as SHA-256 only, valid for 24 hours, consumed with a
single conditional `UPDATE` so a token can win exactly once. Unknown token → `404`, reused → `409`,
expired → `410`.

## Configuration

| Property | Env var | Default |
| --- | --- | --- |
| `awap.tenant-signup.verification-required` | `TENANT_VERIFICATION_REQUIRED` | `true` |
| `awap.tenant-signup.rate-limit.enabled` | `TENANT_SIGNUP_RATE_LIMIT_ENABLED` | `true` |
| `awap.tenant-signup.rate-limit.ip-per-hour` | `TENANT_SIGNUP_IP_PER_HOUR` | `3` |
| `awap.tenant-signup.rate-limit.ip-burst` | `TENANT_SIGNUP_IP_BURST` | `5` |
| `awap.tenant-signup.proof-of-work.enabled` | `TENANT_SIGNUP_PROOF_OF_WORK` | `false` |
| `awap.tenant-signup.log-verification-link` | `TENANT_VERIFICATION_LINK_LOGGING` | `false` |

`infra/docker-compose.yml` sets `TENANT_VERIFICATION_REQUIRED=false` and
`TENANT_SIGNUP_RATE_LIMIT_ENABLED=false`: the local stack and the E2E suite seed tenants through the
public endpoint and sign in immediately. Deployed environments keep both on.

## Operating the signup funnel

Metrics: `awap_tenant_signup_total{outcome, reason}` with `outcome` in `requested`, `verified`,
`resent`, `rejected`. Alerts live in
[`infra/observability/alerts/tenant-signup.rules.yml`](../infra/observability/alerts/tenant-signup.rules.yml):

- `AwapTenantSignupRejectionSpike` — more than 20 rejections in ten minutes; read the `reason` tag.
- `AwapTenantSignupSilent` — no successful request for seven days; the funnel is probably broken.
- `AwapTenantVerificationStalled` — requests arrive but no verification follows; usually e-mail
  deliverability or a wrong verification base URL.

Audit trail (`organization_audit_events`, written through `awap_record_tenant_signup_audit`):
`TENANT_SIGNUP_REQUESTED`, `TENANT_SIGNUP_VERIFIED`, `TENANT_SIGNUP_REJECTED` with the reason. A
rejection that happens before a tenant exists is recorded against the nil UUID
(`00000000-0000-0000-0000-000000000000`).

## Deploy guard

Migration `V68` fails when an existing tenant already holds a reserved slug. That is deliberate: a
silent rename would break a live workspace's URLs, so the deploy stops and a human decides.
