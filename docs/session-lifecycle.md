# Session lifecycle and cookies (issue #402)

The SPA keeps the access and refresh tokens in **HttpOnly cookies**. Only the `awap_session` UI hint
is readable by JavaScript; it never authorises an API call on its own.

## Cookie table

| Cookie | Path | TTL on write | HttpOnly | SameSite | Cleared by |
| --- | --- | --- | --- | --- | --- |
| `awap_access_token` | `/` | `expiresIn` seconds | yes | `awap.security.cookie-same-site` | logout, expiry, failed refresh |
| `awap_refresh_token` | `/api/v1/auth` | 7 days | yes | same | logout (matching path), refresh rotation |
| `awap_session` | `/` | 7 days | **no** (UI hint only) | same | logout, `clearClientSessionCookie()` |
| `awap_session_expires_at` | `/` | access-token TTL | no | `Lax` | logout, `clearSessionExpiry()` |
| `awap_tenant` | `/` | 7 days | no | `Lax` | logout, tenant switch |

`AuthController` owns a single `COOKIE_PATHS` map; both `writeTokenCookies` and `clearTokenCookies`
iterate it, so a deletion always uses the same path and flags as the write. Deleting a path-scoped
cookie from `/` does not remove it in the browser, which is why the refresh cookie is cleared at
`/api/v1/auth`.

## Logout

1. The SPA obtains the `XSRF-TOKEN` cookie (bootstrap via `GET /api/v1/auth/csrf` when absent) and
   sends `POST /api/v1/auth/sso/logout` with `X-XSRF-TOKEN` (`frontend/lib/auth.ts`).
2. The backend revokes the refresh token server-side, denies the access token and emits three
   `Set-Cookie` headers with `Max-Age=0` at the matching paths. The response carries
   `redirectUrl`, the IdP RP-initiated logout URL when the user has a federated identity with an
   end-session endpoint, and an empty string otherwise.
3. On success the SPA clears `awap_tenant`, `awap_session_expires_at` and `awap_session`, then
   navigates to `redirectUrl` only when it is an absolute `https` URL without credentials.
   Empty, relative, protocol-relative, `http`, `javascript`, `data` and `file` values all fall
   back to `/`.
4. On a 403 or another HTTP failure the SPA surfaces the error and **does not navigate** and does
   not clear the cookies. On a network failure it clears the local UI cookies, reports that the
   server session may still be active, and leaves the user on the page. A malformed or empty
   response body is treated as an empty redirect. Concurrent invocations share one request, so a
   double click navigates once.

Immediately after a successful logout, `GET /api/v1/auth/me` returns 401 and `/dashboard` redirects
to `/`. The access token remains valid until its short TTL if it was already copied out of the
cookie; instant access-token revocation is tracked separately.

## CSRF matrix (issue #403)

| Endpoint | CSRF exempt? | Reason |
| --- | --- | --- |
| `POST /api/v1/auth/login` | yes | No session exists yet; credentials are the proof. |
| `POST /api/v1/auth/refresh` | **no** | Cookie-authenticated and state changing (rotates the refresh token). The SPA bootstraps `GET /api/v1/auth/csrf` and sends `X-XSRF-TOKEN`. |
| `POST /api/v1/auth/logout` | **no** | Cookie-authenticated and revokes the session. |
| `POST /api/v1/auth/sso/logout` | **no** | Cookie-authenticated, revokes the session and resolves the IdP end-session URL. The SPA calls this endpoint. |
| `POST /api/v1/tenants` | yes | Public tenant registration; no session exists. |
| `POST /api/v1/tenant-invitations/*/accept` | yes | The one-time invitation token is the proof; no session exists. |
| `POST /internal/tools/**` | yes (CSRF) | Machine-to-machine; the service token and actor assertion are the proof. |

The refresh cookie is HttpOnly while the CSRF cookie is readable. That separation is deliberate: the
browser can prove intent with `X-XSRF-TOKEN` even after the access token or refresh cookie has
rotated, so silent refresh keeps working without weakening the double-submit defence.

## Client IP and brute-force budgets (issue #404)

`awap.security.trusted-proxies` is a comma-separated CIDR list and is **empty by default**. With an
empty list `X-Forwarded-For` is ignored entirely and the socket peer is used, so a client cannot
choose its own rate-limit bucket. When the immediate peer is trusted, the resolver walks the
forwarded chain right-to-left and returns the first hop that is not a trusted proxy. IPv6 addresses
are normalised to their /64 prefix before they become a key, because a single host can rotate
addresses inside a /64.

The auth filter keeps a per-IP budget (10/60 s by default) and an account budget (20/15 min by
default, keyed by `tenantSlug|email`) so an IP-rotating botnet still hits a limit. In `prod` and
`staging` the Redis-backed counter is mandatory; `AuthRateLimitConfigGuard` fails startup otherwise.
The general API filter uses the same resolver.
