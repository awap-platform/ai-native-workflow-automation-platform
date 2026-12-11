# Password policy

The password policy is enforced **server-side** in `com.awap.identity.domain.PasswordPolicy`
(issue #422). Before that change the only policy lived in the browser
(`frontend/lib/passwordPolicy.ts`), so any direct API caller — a script, an integration, the Copilot
tool path — could create an account with `password=123456`.

## Rules

| Rule | Code | Value |
| --- | --- | --- |
| Minimum length | `password.too_short` | 12 characters |
| Maximum length | `password.too_long` | 128 characters (bounds hashing cost) |
| Character classes | `password.too_few_classes` | at least 3 of lowercase / uppercase / digit / symbol |
| Passphrase exception | — | 20+ characters satisfy the class rule without mixing classes |
| Weak list | `password.common` | 10 000 entries, case-insensitive |
| Account identifiers | `password.contains_identifier` | must not contain the tenant slug, the e-mail / local part or a name token (identifiers shorter than 3 characters are ignored) |
| Reuse | `password.reused` | the last 5 passwords of the account |

Blank passwords are rejected with `password.blank`. Length, classes and the weak list are checked
by the `@ValidPassword` constraint on the request DTO; the identifier and history rules need
account context and are checked by `PasswordPolicyService` in the use case. Both surface through
the same `ProblemDetails.errors[]` entry (`field`, `message`, `code`).

## Hashing

`MigratingPasswordEncoder` writes **Argon2id** and still reads legacy **BCrypt** hashes:

| Parameter | Value |
| --- | --- |
| Memory | 19 456 KiB (19 MiB) |
| Iterations | 2 |
| Parallelism | 1 lane |
| Salt / hash | 16 / 32 bytes |
| Stored format | `{argon2}$argon2id$v=19$m=19456,t=2,p=1$…` |

Hashes written before the migration have no `{id}` prefix. The encoder falls back to BCrypt for
them and reports them as upgradable, so the **first successful login** re-encodes the hash through
`awap_update_password_hash` (a `SECURITY DEFINER` helper, because the login runs before the tenant
context exists and row-level security would hide the row). Nothing about the clear-text password is
logged.

## History

`password_history` stores one row per password set (`id`, `tenant_id`, `user_id`,
`password_hash`, `created_at`) with the standard tenant RLS policy. It is pruned to the last 5 rows
per account on every write, so it cannot grow without bound.

## Published policy

`GET /api/v1/auth/password-policy` returns the thresholds and every rule with its stable code. The
frontend reads it (`frontend/lib/api/passwordPolicy.ts`) and falls back to the same defaults when
the call fails; the browser check stays UX only, the server decision is authoritative.

## Weak list provenance

`backend/identity/src/main/resources/security/weak-passwords.txt` is the
[SecLists](https://github.com/danielmiessler/SecLists) `10k-most-common.txt` word list (MIT
licensed, © Daniel Miessler). It is a static classpath resource so a rejection is deterministic and
needs no network access. A missing or empty resource fails startup rather than silently disabling
the rule.

The file is **generated, never edited by hand** (issue 533). Its header records the source, the
retrieval date, the entry count and the canonical SHA-256, and a sibling
`weak-passwords.txt.sha256` carries the same hash. `WeakPasswordList.loadDefault()` verifies that
checksum at startup — a tampered or half-copied list fails loudly — and logs one `WARN` when the
retrieval date is older than 180 days.

| Piece | Value |
| --- | --- |
| Importer | `scripts/security/import-weak-passwords.mjs --download` (or `--input <file>`) |
| Normalisation | trim, lower-case, drop blanks and comments, de-duplicate, sort |
| Minimum | 9 000 unique entries; below that the importer refuses to write |
| Checksum | SHA-256 over the sorted entries, one per line, no header |
| Refresh | `.github/workflows/weak-password-refresh.yml` runs the importer quarterly and opens one pull request whose diff is the review |

The list applies to **new** passwords only: existing hashes are never re-validated, so a refresh
cannot lock a user out.
