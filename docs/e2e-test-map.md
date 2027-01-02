# E2E test map (Playwright)

The suite lives in [`frontend/e2e`](../frontend/e2e) and runs in two modes:

- **PR mode** (`pnpm test:e2e`): the Next.js dev server is started by `webServer`, the API is
  mocked per spec, no database is required. Fast and deterministic. The live journey spec is
  ignored by [`playwright.config.ts`](../frontend/playwright.config.ts) unless
  `E2E_LIVE_STACK=1`.
- **Stack mode** (`E2E_LIVE_STACK=1`, the CI `e2e` job): `docker compose` provides Postgres/Kafka,
  MinIO, ClamAV, the fake webhook, the built backend and the frontend; `e2e/global-setup.ts` waits
  for `GET /actuator/health` and the frontend, then seeds tenant A, tenant B and an `EMPLOYEE` user
  in tenant A through `POST /api/v1/tenants` and the invitation flow (issue 540). Every identity is
  derived from `E2E_SEED_SUFFIX`, so the specs can rebuild the same e-mails without a fixture file
  crossing the process boundary, and a 409 on the tenant or the invitation is treated as a
  successful re-run.
  The job sets `KAFKA_ENABLED=true` so the outbox relay delivers analytics, `CLAMAV_ENABLED=true`
  for the real scan pipeline, `MINIO_PUBLIC_ENDPOINT=http://localhost:9000` so presigned URLs point
  at the host-published port, and `FILE_SCAN_INTERVAL_MS=1000` so a scan completes within the test
  budget. `AI_NODE_ENABLED=true` lets the Copilot journey start a real AI_TASK workflow and observe
  the low-confidence HITL handover. Buckets are created by the `minio-init` provisioner (re-run in
  the foreground before the suite), so the backend keeps `FILE_MANAGE_BUCKETS=false`. Issue 623 adds
  the `stub-idp` service (full profile): a local OIDC/SAML identity provider on port 9095 with a
  TLS end-session page on port 9096 that generates a throwaway key and certificate at startup. The browser resolves `stub-idp` to the
  published port and the backend reaches it through `extra_hosts`, so both sides share one issuer
  URL; the frontend image proxies `/api/v1/auth/sso/*` to the backend
  (`API_PROXY_TARGET=http://backend:8080`) so the public base URL stays the browser origin.
  The in-network
  `fake-webhook` is the allowlisted and SSRF-trusted target for the combined scenario; its
  `/control`, `/reset` and `/requests` endpoints are published on port 9099 for assertions.

Both modes use one worker (fixtures stay deterministic) and retry once on CI with traces,
screenshots and video retained on failure.

### Browsers and the nightly `@negative` matrix (issue 541)

`playwright.config.ts` builds its projects from `E2E_BROWSERS` ([`lib/e2eBrowsers.ts`](../frontend/lib/e2eBrowsers.ts)):

| `E2E_BROWSERS` | Projects |
|---|---|
| unset / empty | `chromium` only — the PR run |
| `firefox` | `firefox` only |
| `chromium,firefox,webkit` | all three, in that order (duplicates and blanks are dropped) |
| anything else | the config throws at load time, so the job fails instead of running the wrong engine |

The nightly `E2E @negative (matrix)` job runs `pnpm exec playwright test --grep @negative --workers=1`
once per engine with `E2E_BROWSERS` set to that engine, uploads the report per browser and **fails
when the selection is empty**, so a renamed tag cannot silently empty the matrix. The selection is
the mocked negative suite (seven tests in three files today); the stack-only negative specs stay in
the `End-to-End Tests` job, which is where the Compose stack exists.

Run a subset locally:

```bash
pnpm exec playwright test --grep @negative                  # mocked negatives, Chromium
E2E_BROWSERS=webkit pnpm exec playwright test --grep @negative
pnpm exec playwright test --grep @negative --list          # what the nightly job would run
```

| Acceptance criterion (issue #128 §6/#7, issue #158) | Spec | Mode |
|---|---|---|
| Register a tenant and return to login | [`auth-journey.spec.ts`](../frontend/e2e/auth-journey.spec.ts) — `registration` | mocked |
| Wrong password shows an inline error and does not navigate | `auth-journey.spec.ts` — `login` | mocked |
| Login redirects to the dashboard | `auth-journey.spec.ts` — `login` | mocked |
| A user without an active tenant is routed to tenant selection | `auth-journey.spec.ts` — `session` | mocked |
| Protected routes redirect an expired session to login | `auth-journey.spec.ts` — `session` | mocked |
| Configured SSO providers render as buttons and send the browser to the provider start URL; a failed discovery hides the buttons and keeps password login | [`sso.spec.ts`](../frontend/e2e/sso.spec.ts) — `sso discovery` | mocked |
| A tenant administrator creates, edits, disables and deletes an SSO provider from `/admin/sso`; a non-admin session sees the forbidden state and no mutation controls | [`admin-sso.spec.ts`](../frontend/e2e/admin-sso.spec.ts) — `admin sso providers` | mocked |
| Signing out of an SSO session reaches the configured IdP end-session URL; a password session with an empty redirect lands on `/` | [`sso-logout.spec.ts`](../frontend/e2e/sso-logout.spec.ts) — `sso logout` | mocked |
| OIDC login maps a role claim to MANAGER and signs out to the IdP end-session URL | [`sso-live.spec.ts`](../frontend/e2e/sso-live.spec.ts) — `OIDC login maps` | stack |
| SAML POST binding logs in with a mapped role; an unmapped OIDC claim falls back to EMPLOYEE | `sso-live.spec.ts` — `SAML POST binding`, `unmapped role claim` | stack |
| Invalid SAML signature, replayed assertion id, expired assertion, tampered state, IdP token 503 and a disabled provider are rejected without a session | `sso-live.spec.ts` — negative journeys | stack |
| Tenant isolation: the active tenant travels in `X-Tenant-Id` | [`tenant-isolation.spec.ts`](../frontend/e2e/tenant-isolation.spec.ts) | mocked |
| A cross-tenant rejection renders no foreign rows | `tenant-isolation.spec.ts` | mocked |
| No critical/serious axe violations on the shell | [`accessibility.spec.ts`](../frontend/e2e/accessibility.spec.ts) | mocked |
| CSP, HSTS and friends on every response | [`security-headers.spec.ts`](../frontend/e2e/security-headers.spec.ts) | mocked |
| Seeded tenant exists for live journeys | [`global-setup.ts`](../frontend/e2e/global-setup.ts) | stack |
| A user logs in, selects the seeded tenant and sees the dashboard counts from the real API | [`live-journey.spec.ts`](../frontend/e2e/live-journey.spec.ts) — `dashboard` | stack |
| A published workflow starts and the instance reaches COMPLETED | `live-journey.spec.ts` — `workflow` | stack |
| A task is approved and the API status becomes APPROVED | `live-journey.spec.ts` — `task` | stack |
| A new document is uploaded, scanned and PROMOTED before download is enabled | `live-journey.spec.ts` — `document` | stack |
| Analytics aggregates include WORKFLOW_COMPLETED and the page renders the real count | `live-journey.spec.ts` — `analytics` | stack |
| A DECISION node gets two conditional edges through the inspector | [`workflow-designer-conditions.spec.ts`](../frontend/e2e/workflow-designer-conditions.spec.ts) — `branches` | mocked |
| Save is blocked while an edge condition is invalid | `workflow-designer-conditions.spec.ts` — `guard` | mocked |
| The legend and axe checks pass on the designer | `workflow-designer-conditions.spec.ts` — `accessibility` | mocked |
| An upload flows through live status to PROMOTED and enables download | [`document-scan-live.spec.ts`](../frontend/e2e/document-scan-live.spec.ts) — `uploads` | mocked |
| Scan status updates rows without a refresh and gates download on PROMOTED | `document-scan-live.spec.ts` — `updates` | mocked |
| INFECTED shows an alert, an aria-live announcement and keeps download disabled | `document-scan-live.spec.ts` — `announces` | mocked |
| A clean PDF traverses QUARANTINED → SCANNING → CLEAN → PROMOTED (real MinIO + ClamAV), the SSE stream reports every transition and the presigned GET works only after promotion | [`document-scan-real.spec.ts`](../frontend/e2e/document-scan-real.spec.ts) — `clean` | stack |
| EICAR reaches INFECTED and the download is forbidden (real ClamAV) | `document-scan-real.spec.ts` — `infected` | stack |
| 500 MB and unsupported formats are rejected with 413/415 and tenant B cannot download tenant A's file | `document-scan-real.spec.ts` — `limits` | stack |
| DECISION routes to PARALLEL; TASK, WEBHOOK and DELAY all report before MERGE completes; exactly one HMAC-signed webhook request, one completion notification and the completed analytics aggregate exist; a clean PDF is PROMOTED in the same run; the backend health endpoint reports the AI layer `UP` | [`combined-automation-live.spec.ts`](../frontend/e2e/combined-automation-live.spec.ts) — `combined` | stack |
| A failed parallel branch prevents MERGE from completing and fails the workflow | `combined-automation-live.spec.ts` — `branch failure` | stack |
| A webhook that keeps returning 5xx exhausts its attempt budget, reaches DEAD and fails the workflow | `combined-automation-live.spec.ts` — `retry DLQ` | stack |
| An EICAR upload reaches INFECTED and stays undownloadable | `combined-automation-live.spec.ts` — `infected` | stack |
| A paused instance does not advance on task approval until it is resumed | `combined-automation-live.spec.ts` — `paused` | stack |
| A natural-language Copilot request previews, confirms and starts exactly one instance; the AI_TASK waits for HITL, approval completes the workflow, the correlation ID is echoed end to end, a duplicate key replays the same instance and metrics count the two logical calls | [`copilot-journey.spec.ts`](../frontend/e2e/copilot-journey.spec.ts) — `copilot HITL` | stack |
| Nightly live-provider variant of the Copilot journey against a configured OpenAI-compatible provider | [`copilot-live-provider.spec.ts`](../frontend/e2e/copilot-live-provider.spec.ts) — `live provider` | stack + `E2E_AI_LIVE_PROVIDER=1` |
| Sign-out ends the session: `/auth/me` is 401, a replayed refresh cookie is 401 and a protected route redirects (T37-N01..N03) | [`auth-journey.spec.ts`](../frontend/e2e/auth-journey.spec.ts) — `session lifecycle` (`@negative`) | mocked |
| A tenant-scope denial renders the forbidden state with no action buttons (T37-N04) | [`authorization.spec.ts`](../frontend/e2e/authorization.spec.ts) — `task authorization` (`@negative`) | mocked |
| An employee sees only their own work items, never the tenant-wide list (T37-N06) | `authorization.spec.ts` — `task authorization` (`@negative`) | mocked |
| A tenant admin saves a Slack destination and sees the masked row; a non-allowlisted URL is rejected with the server message; a preference toggle survives reload | [`notification-settings.spec.ts`](../frontend/e2e/notification-settings.spec.ts) — `notification settings` | mocked |
| A tenant admin configures a Teams destination, probes the local receiver, observes 500 then 200, rejects a disallowed host without saving, hits the probe rate limit and persists preference fallback configuration | [`notifications-live.spec.ts`](../frontend/e2e/notifications-live.spec.ts) — `live notification configuration and delivery` | stack |
| Acting on another user's task surfaces the refusal and leaves the task unchanged (T37-N05) | `authorization.spec.ts` — `task authorization` (`@negative`) | mocked |
| Tenant B's admin cannot list, read or act on tenant A's tasks, and a spoofed `X-Tenant-Id` with tenant B's session is still refused | [`authorization-live.spec.ts`](../frontend/e2e/authorization-live.spec.ts) — `cross-tenant` (`@negative`) | stack |
| Tenant B's admin cannot read tenant A's workflow instance or logs, sees no documents and cannot resolve a foreign document id; tenant A still reads its own instance | `authorization-live.spec.ts` — `instances and documents` (`@negative`) | stack |
| An EMPLOYEE is denied the tenant-wide task scope, sees only their own work items, cannot complete another user's task (`TASK_ACCESS_DENIED`) and can complete their own | `authorization-live.spec.ts` — `employee` (`@negative`) | stack |
| The Copilot cannot complete a foreign task: the tool call fails and the task's state is unchanged | `authorization-live.spec.ts` — `Copilot foreign task` (`@negative`) | stack |
| A 500 on the inbox shows a retry and never a bare status code (T37-N10; correlation rendering is pinned by `QueryState.test.tsx`) | [`error-states.spec.ts`](../frontend/e2e/error-states.spec.ts) — `task failure UX` (`@negative`) | mocked |
| A 429 on a decision is classified as a rate limit, never a status code (T37-N11) | `error-states.spec.ts` — `task failure UX` (`@negative`) | mocked |

## Backend knowledge and analytics E2E (issue #308)

The knowledge search and advanced analytics journey is a JUnit suite rather than a Playwright spec,
because indexing, hybrid retrieval and the PostgreSQL aggregates are backend concerns:

| Acceptance criterion (issue #308) | Test | Mode |
|---|---|---|
| A seeded document is chunked, PII-redacted, indexed and returned by tenant-scoped search | `KnowledgeAnalyticsE2ETest` — `seededDocumentIsIndexedSearchedAndCountedAsAnAnalyticsStep` | PR (in-memory OpenSearch fake) |
| The search/process step lands in the daily aggregate, percentiles, bottleneck and group summary | same test | PR |
| Tenant A never sees tenant B documents or aggregates; a foreign hit in the response is dropped | `tenantIsolationHoldsForIndexingSearchAndAnalytics`, `aForeignTenantDocumentInTheResultIsFilteredOut` | PR |
| An empty index is an explicit no-answer; an OpenSearch outage returns no hits and increments the fallback counter | `emptyIndexReturnsAnExplicitNoAnswer`, `openSearchOutageDegradesToNoHitsWithoutAFabricatedAnswer` | PR |
| An analytics sink outage never breaks the search path | `analyticsSinkOutageNeverFailsTheSearchPath` | PR |
| Blank/malformed content is rejected without an exception or a partial document | `malformedContentIsRejectedSafely` | PR |
| The same journey against a real OpenSearch container, including the kNN branch and index refresh polling | `KnowledgeAnalyticsOpenSearchIntegrationTest` | stack (Testcontainers) |

The deterministic suite runs in the `e2e` CI job (`Knowledge search and analytics E2E contract`) and
in the `backend` job; the Testcontainers variant runs in the `backend` job and skips itself when
Docker is unavailable.

## Phase 7 documents, notifications and templates

All Phase 7 journeys are deterministic Playwright tests with mocked HTTP/SSE transports, so they run
in the dependency-free PR `e2e` job:

| Acceptance criterion | Test | Mode |
|---|---|---|
| T7-01 upload → QUARANTINED → SCANNING → CLEAN → PROMOTED, download only at PROMOTED | [`phase-7-documents-notifications.spec.ts`](../frontend/e2e/phase-7-documents-notifications.spec.ts) — `T7-01` | PR |
| Interrupted upload aborts the PUT and deletes the pending version | same spec — `cancels an interrupted upload` | PR |
| T7-02 INFECTED alert, download blocked | same spec — `T7-02` | PR |
| T7-03 unsupported format (415) rejected locally and server 413 surfaced | same spec — `T7-03` | PR |
| T7-04 version list and archive | same spec — `T7-04` | PR |
| SCAN_FAILED re-queue | same spec — `re-queues a SCAN_FAILED scan` | PR |
| T7-05 read/unread transition decrements the badge | same spec — `T7-05` | PR |
| Filters and bulk read | same spec — `filters notifications and performs a bulk read` | PR |
| T7-06 template preview with variables | same spec — `T7-06` | PR |
| Empty-variable warning does not block preview | same spec — `warns about an empty variable` | PR |
| T7-08 axe on the INFECTED alert | same spec — `T7-02` AxeBuilder assertion | PR |
| T7-09 SSE drop → polling fallback | same spec — `T7-09` | PR |
| T7-10 timeline/inbox visual diff < 0.1% | [`visual-baseline.spec.ts`](../frontend/e2e/visual-baseline.spec.ts) — `documents`, `notifications` | PR |

## Component-contract tests and coverage (issue #416)

UI behaviour is pinned at the component level so Playwright is reserved for cross-page journeys.
The Jest suite now covers the user-facing set with happy, empty, error/loading where applicable,
keyboard interaction and a `jest-axe` assertion:

| Component | Suite |
|---|---|
| `TaskInbox` | [`TaskInbox.test.tsx`](../frontend/components/tasks/__tests__/TaskInbox.test.tsx) |
| `TaskFilters` | [`TaskFilters.test.tsx`](../frontend/components/tasks/__tests__/TaskFilters.test.tsx) |
| `BulkActionBar` | [`BulkActionBar.test.tsx`](../frontend/components/tasks/__tests__/BulkActionBar.test.tsx) |
| `TaskBadges` | [`TaskBadges.test.tsx`](../frontend/components/tasks/__tests__/TaskBadges.test.tsx) |
| `TaskList` / `TaskWorkItem` | existing suites under `components/tasks/__tests__` |
| `OrgTreeNode` | [`OrgTreeNode.test.tsx`](../frontend/components/organizations/__tests__/OrgTreeNode.test.tsx) |
| `AccessSummary` | [`AccessSummary.test.tsx`](../frontend/components/onboarding/__tests__/AccessSummary.test.tsx) |
| `AnalyticsChart` / `DrilldownTable` | `components/analytics/__tests__` |
| `SessionTimeoutWarning` / `GlobalCommandPalette` | `components/layout/__tests__` |
| `SuggestionCards` / `GuardrailWarnings` | `components/copilot/__tests__` |
| `NotificationInbox` / `NotificationTemplateEditor` | existing suites under `components/notifications/__tests__` |

Coverage is measured by Jest (`coverageProvider: v8`) and enforced twice:

- `jest.config.ts` has a global ratchet floor (statements/lines 65%, branches/functions 60%),
  measured at issue #416 time and raised over time.
- `scripts/coverage-trend.mjs --check` compares `coverage-summary.json` with
  `scripts/coverage-baseline.json` and fails on a regression beyond 0.2%.
- `scripts/check-changed-line-coverage.mjs` fails when a changed line in `components/` or `lib/`
  has zero Istanbul coverage. The CI `Frontend` job uploads `frontend/coverage`.

Playwright keeps the journeys that cross pages or need a real browser: authentication, tenant
isolation, workflow designer, document scan pipeline, Copilot HITL and the live stack journeys
above.

## Accessibility route and state matrix (issue 740)

`e2e/accessibility.spec.ts` scans every route and state declared in
[`e2e/a11yFixtures.ts`](../frontend/e2e/a11yFixtures.ts) with axe (`wcag2a`, `wcag2aa`, `wcag21a`,
`wcag21aa`) and fails on any `critical` or `serious` violation. The matrix below is the complete
set the spec iterates over (24 routes, 40 route/state pairs); every pair produces one entry in
`frontend/a11y-report/report.json`:

| Screen | Path | States scanned |
|---|---|---|
| `login` | `/` | empty |
| `register` | `/register` | empty |
| `invitation` | `/invitations/accept?token=demo-token` | empty |
| `select-tenant` | `/select-tenant` | populated |
| `dashboard` | `/dashboard` | empty, populated |
| `copilot` | `/copilot` | empty, populated |
| `tasks` | `/tasks` | empty, populated |
| `task-detail` | `/tasks?task=task-1` | populated |
| `workflows` | `/workflows` | empty, populated |
| `workflow-designer` | `/workflows/designer` | empty, populated |
| `form-builder` | `/forms/builder` | empty, populated |
| `form-fill` | `/forms/fill` | empty, populated |
| `documents` | `/documents` | empty, populated |
| `notifications` | `/notifications` | empty, populated |
| `notification-templates` | `/notification-templates` | empty, populated |
| `analytics` | `/analytics?from=2026-11-02&to=2026-11-08` | empty, populated |
| `admin` | `/admin` | empty, populated |
| `operate` | `/admin/operate` | empty, populated |
| `audit` | `/admin/audit?from=2026-11-02&to=2026-11-08` | empty, populated |
| `instances` | `/instances` | empty, populated |
| `instance-detail` | `/instances/inst-1` | populated |
| `organizations` | `/organizations` | empty, populated |
| `admin-csp` | `/admin/csp` | empty |
| `design-system` | `/design-system` | empty |

`node scripts/a11y/check-matrix-coverage.mjs a11y-report/report.json` compares the report with
`SCREENS` and fails when a pair is missing, duplicated or no longer declared; the `End-to-End Tests`
job runs it right after the Playwright suite, so a route dropped from the spec cannot stay green.
The same spec adds a keyboard-focus walk on every screen, the skip-link check, landmark and `h1`
counts, the forced-colors axe run on five screens, and `e2e/accessibility-protocol.spec.ts` covers
the T1 to T10 and U1 to U6 structural protocol checks.

The negative journeys the suite pins on the mocked stack are the unauthenticated and expired-session
redirects (`auth-journey.spec.ts`), the tenant-scope and cross-actor authorization denials
(`authorization.spec.ts`), a 500 inbox with retry, a 429 decision and an invalid CSRF token on a
decision (`error-states.spec.ts`), the JS-disabled notice (`shell.spec.ts`) and the slow-network
notice, 320 px reflow and 200% zoom checks (`responsive.spec.ts`). The live cross-tenant refusals
run in the stack-mode `authorization-live.spec.ts`.


### Local full-stack demo smoke (issue 746, 2027-01-02)

Run the deterministic business journey against the Compose full profile after
`make reset && make up` (with `AI_INTERNAL_TOKEN` and `AI_ACTOR_SECRET` set as described in
`infra/.env.example`):

```sh
node infra/scripts/smoke-demo.mjs --evidence docs/smoke/2027-01-02-local-demo.json
```

The script exits non-zero with the failing step name. It asserts observable state at
every step, not only HTTP status: tenant seed and login, workflow definition publish,
workflow instance COMPLETED, form submission listed, task APPROVED and REJECTED,
clean document PROMOTED and downloadable, EICAR document INFECTED with download 403,
WORKFLOW_COMPLETED notification delivered, analytics count >= 1 and the Copilot
knowledge search answering with an explicit no-answer (or a citation). It also runs
`scripts/verify-tracing.sh` and stops Redis to prove readiness returns 503 while the
frontend shell still renders (200), then restores Redis and waits for 200 UP.

Recorded run: 13 steps passed, evidence in `docs/smoke/2027-01-02-local-demo.json`.
Defects found and fixed with regression runs during this smoke:

- `scripts/verify-tracing.sh` rejected the base profile value
  `probability: ${OTLP_SAMPLING_PROBABILITY:1.0}`; it now accepts the env placeholder
  whose default is 1.0.
- `MinioFileObjectStore` sent `ExpiredObjectDeleteMarker=false` together with
  expiration days, which current MinIO rejects and broke every document upload on a
  fresh stack; it now omits the marker flag and logs the failing bucket, with unit
  tests covering the lifecycle payload and the wrapped failure.

Port conflict preflight remains covered by `infra/test/stack.test.mjs`
(`assertPortsFree`), and the unit suite `infra/test/smoke-demo.test.mjs` covers every
assertion and the readiness negative flow with fakes.

### Local full-stack run (issue 740, 2027-01-02)

Re-run on main at `a922730` against the Compose full profile (`make reset`, all health endpoints
ready, Kafka/MinIO/Debezium provisioned, seeded tenant login verified) with the same environment as
the `End-to-End Tests` job (`E2E_EXTERNAL_STACK=1`, `E2E_LIVE_STACK=1`, `CI=true`):

- `pnpm exec playwright test --workers=1`: 481 passed, 3 conditional skips (the two
  `tenant-verification.spec.ts` cases need the verification-on stack, and the 320 px mobile
  `instance-detail` visual check is intentionally skipped), 0 failed.
- One flaky retry was investigated, not accepted: `login-security.spec.ts` "returnTo cannot become
  an open redirect" raced the real backend's 401 on `/auth/me` because the spec mocked the login and
  tenant responses but not the current-user response, so the client saw an expired session and
  redirected to `/?reason=expired`. Both 200-login tests now mock `/auth/me`; the file ran three
  times with `--retries=0` (21 passed).
- `node scripts/a11y/check-matrix-coverage.mjs a11y-report/report.json` reported all 24 routes and
  40 states covered; the axe matrix recorded zero critical or serious violations.

## Conventions

- Seed values come from [`lib/e2eSeed.ts`](../frontend/lib/e2eSeed.ts); the live journey and the
  global setup both call `seedPlan()` with the same `E2E_SEED_SUFFIX`, so the slug/email include
  the CI run id and parallel or nightly runs never collide. A repeated run with the same suffix
  reuses the tenant (409 is treated as success).
- Issue 540 adds `identityPlans()`: tenant A, tenant B and an `EMPLOYEE` inside tenant A, plus
  `seedEmployee()` for the invitation/acceptance flow. Each identity gets its own request context in
  [`e2e/identities.ts`](../frontend/e2e/identities.ts), so a session cookie can never leak between
  callers; the specs assert the server's answer, never a cookie.
- The live journey is environment-gated rather than skipped: `playwright.config.ts` excludes it
  from the dependency-free PR run, so no `test.skip` is introduced.
- The nightly live-provider run sets `E2E_AI_LIVE_PROVIDER=1`, `AI_PROVIDER=openai`,
  `AI_OPENAI_BASE_URL`, `AI_OPENAI_API_KEY` and `AI_OPENAI_MODEL`; the scheduler records the model
  version in the run log. PR CI always uses the deterministic local heuristic provider.
- No `test.skip` is allowed without a linked issue and an expiry date.
- A spec tagged `@negative` is either part of the mocked PR run or explicitly stack-gated in
  `playwright.config.ts`; `lib/__tests__/e2eNegativeInventory.spec.ts` pins the inventory and the
  count Playwright reports, so adding or dropping a case is a deliberate change.
- Artifacts: `frontend/playwright-report` (HTML) and `frontend/test-results` (trace/video/screenshot)
  are uploaded by the `e2e` job on every run/failure respectively; the live journey runs in the
  same job, so its traces and videos use the same pipeline.
