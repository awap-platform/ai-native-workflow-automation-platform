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
   sends `POST /api/v1/auth/logout` with `X-XSRF-TOKEN`.
2. The backend revokes the refresh token server-side and emits three `Set-Cookie` headers with
   `Max-Age=0` at the matching paths.
3. On success the SPA clears `awap_tenant`, `awap_session_expires_at` and `awap_session`, then
   navigates to `/`.
4. On a 403 or another HTTP failure the SPA surfaces the error and **does not navigate**. On a
   network failure it clears the local UI cookies, reports that the server session may still be
   active, and leaves the user on the page.

Immediately after a successful logout, `GET /api/v1/auth/me` returns 401 and `/dashboard` redirects
to `/`. The access token remains valid until its short TTL if it was already copied out of the
cookie; instant access-token revocation is tracked separately.
