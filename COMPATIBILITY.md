# Compatibility Matrix

This matrix records the fixed versions and the results of the pilot
compatibility verification performed before development started. It is updated
on every version change (see `CLAUDE.md` — Version Compatibility Rules).

## Fixed Versions

| Component | Fixed Version | Verified | Notes |
|---|---|---|---|
| Java | 25 (LTS, Temurin) | ✅ | `mvn verify` BUILD SUCCESS with Spring Boot 4.1.3 |
| Spring Boot | 4.1.3 | ✅ | Parent BOM; `--release 25` compile |
| Maven | 3.9.x | ✅ | 3.9.9 used for the pilot test; Maven Wrapper committed |
| TypeScript | 7.0.2 | ✅ | Native compiler; `typecheck`/`build` on TS 7, `lint` via TS 6 API |
| Next.js | 16.4.x | ✅ | `next build` (Turbopack) OK |
| React | 19.3.x | ✅ | |
| Node.js | 26 LTS | ✅ | |
| pnpm | 12.x | ✅ | |
| Python | 3.15.x (uv) | ✅ | uv-managed with committed `uv.lock`; patch pin in `ai-layer/.python-version`; cp315 wheels verified |
| FastAPI | 0.135.x | ✅ | installed via `uv` from PyPI |
| LangChain | not installed | n/a | Removed on purpose; the agent never imports it (see [ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md)) |
| LangGraph | 1.3.6 | ✅ | installed via `uv` from PyPI; the 1.3.x line is pinned to `==1.3.6` in `ai-layer/pyproject.toml` |
| langchain-core | 1.9.7 | ✅ | transitive dependency of LangGraph, pinned only in `ai-layer/uv.lock` |

## Held dependency lines

A hold is a decision with an expiry, not a pin. Each row names the rule in `renovate.json`, why the
line is held, and what unlocks it; `renovate.json` carries the same text in the rule's `description`
so the reminder sits next to the constraint. Line-level holds (`<16.5.0`, `<4.2.0`, …) keep patch and
minor releases flowing, so a hold never starves the repository of security fixes.

| Line held | Rule | Why | Unlock condition | Owner / review |
|---|---|---|---|---|
| Spring Boot `<4.2.0` | `allowedVersions` | `awap-common` still uses `com.fasterxml.jackson`; Boot 4.2 moves the default mapper to Jackson 3 | Jackson 2 -> 3 migration lands (`docs/adr/0005-jackson-bom-override.md`) | Backend · next major window |
| springdoc `<3.2.0` | `allowedVersions` | springdoc 3.2 moves swagger-core to `tools.jackson` and drops the Jackson 2 databind the backend uses | same time as the Jackson 3 migration | Backend · next major window |
| spring-cloud `<2026` | `allowedVersions` | spring-cloud 2026 requires Spring Boot 4.2 | after the Spring Boot 4.2 row | Backend · next major window |
| `org.apache.avro:avro` `<1.12.0` | `allowedVersions` | Avro 1.12 enforces `ClassSecurityValidator`, so every `SpecificRecord` round trip needs the event packages trusted first | the event packages are trusted and the round-trip serialization tests pass | Backend · next major window |
| Next.js `<16.5.0` | `allowedVersions` | the 16.5.1 group failed the login-security E2E spec | that spec passes on 16.5.x | Frontend · every major window |
| `@axe-core/playwright` `<4.14.0` | `allowedVersions` | 4.14 adds `label-content-name-mismatch` and WCAG 2.2 rules the current UI does not satisfy | the a11y fixes land | Frontend · every major window |
| `typescript-6` `<7.0.0` | `allowedVersions` | the alias exists so the OpenAPI generator gets the TypeScript 6 JavaScript factory API; TS 7's native compiler has none | `openapi-typescript` supports TS 7 | Frontend · check per Renovate cycle |
| `io.minio:minio` `<9.0.0` | `allowedVersions` | 9.0 renames the client surface (`ComposeSource`/`CopySource` -> `SourceObject`, `io.minio.http.Method`, `MakeBucketArgs` -> `CreateBucketArgs`) | the file-object store migration lands | Backend · separate issue |
| postgres `<17` | `allowedVersions` (docker) | data-layer majors; 17, 18 and 19 each need a dump/restore rehearsal | restore drill passes on the target major | Infra · runbook |
| redis `<8` | `allowedVersions` (docker) | persistence and ACL default changes affect the rate-limit and notification paths | Redis migration note + stack smoke test | Infra · runbook |
| Kafka / Schema Registry `<8` | `allowedVersions` (docker) | broker protocol and the two images move together | `docs/cdc-cutover-runbook.md` | Infra · runbook |
| OpenSearch `<3` | `allowedVersions` (docker) | 3.x drops index/mapping behaviour the knowledge index relies on | knowledge re-index rehearsal | Infra · runbook |
| `@playwright/test` `<1.66.0` | `allowedVersions` + `~1.65.2` range (lock file maintenance ignores `allowedVersions`) | Playwright 1.66 ships Chromium 160; the committed visual baselines were rendered on Chromium 159 and 85 visual assertions fail on the new browser | the visual baselines are regenerated on Chromium 160 in a dedicated PR | Frontend · check per Renovate cycle |
| `protobuf-java-util` / `checker-qual` | taken, no hold | — | — | — |

Every hold is re-read at the monthly major window (see
`docs/repository-governance.md`): a row whose unlock condition is met is removed in the same PR that
takes the upgrade, and a row that has been re-read without progress gets a tracking issue instead of
another silent month.

## AI Layer Notes

- The AI Layer environment is managed **with uv**; `ai-layer/pyproject.toml`
  and the committed `ai-layer/uv.lock` are the single source of truth.
- Python stays on the 3.15 line (`requires-python = ">=3.15.0,<3.16"`); the
  patch release is pinned in `ai-layer/.python-version`. C-based dependencies
  (`grpcio`, `pydantic-core`) are verified by the pilot compatibility
  check (`ai-layer/compat_check.py`).
- `langgraph` (1.3.x) is installed from PyPI through `uv` and pinned to `1.3.6` in
  `ai-layer/pyproject.toml`.
- The `langchain` meta-package is **not installed**: the agent imports neither `langchain` nor
  `langchain_core` directly ([ADR-0009](docs/adr/0009-ai-langgraph-not-langchain.md)).
  `langchain-core` 1.9.7 arrives only as a transitive dependency of LangGraph, pinned in
  `ai-layer/uv.lock`.
- `scripts/test/compatibilityMatrix.test.mjs` fails the Docs Drift job when this matrix contradicts
  `ai-layer/pyproject.toml` or `ai-layer/uv.lock`.
- `environment.yml` was removed; the AI layer no longer depends on conda.

## Frontend Notes

- TypeScript 7.0.2 (native compiler) is pinned in `frontend/package.json`.
- `tsconfig.json` enables `strict`, `noUncheckedIndexedAccess` and
  `exactOptionalPropertyTypes`.
- `pnpm typecheck` (`next typegen && tsc --noEmit`) and `pnpm build` run on
  TypeScript 7.0.2.
- `pnpm lint` runs ESLint via `scripts/lint.mjs`, which redirects
  typescript-eslint to the `typescript-6` alias (TypeScript 6 API) until
  typescript-eslint ships TS 7 support (typescript-eslint#10940).

## Version Upgrade Policy

- Upgrades are performed only through Renovate / Dependabot after CI passes.
- On every upgrade: OWASP Dependency Scan, `mvn verify`,
  `pnpm build && pnpm typecheck && pnpm lint`, `ruff check`, and
  `uv sync --locked` must pass.
- A PR containing an incompatible version is automatically rejected in CI.

## Jackson BOM security override

`backend/pom.xml` pins `jackson-2-bom.version` to 2.21.7 and `jackson-bom.version` to 3.1.7 to
close CVE-2026-89407, CVE-2026-89425, CVE-2026-68497, CVE-2026-91776 and CVE-2026-91777 (Spring
Boot 4.1.3 manages lower versions).

- Removal condition: Spring Boot's own BOM manages at least 2.21.7 (Jackson 2) and 3.1.7
  (Jackson 3).
- Enforcement: `backend/scripts/check-jackson-versions.sh` runs in CI and fails below the floor.
- Compatibility: `JacksonCompatibilityTest` covers UUID/Instant round-trips, unknown fields,
  strict mode and the Avro payload shape.
- Regression signal: the `Vulnerability Scan` CI job publishes a severity breakdown/annotations
  and escalates repeated `main` failures; a gated Jackson finding points back to this floor. See
  runbook O21 (`docs/operations-runbook.md#o21--trivy-regression-signal-issue-162`).
- Decision record and removal checklist: `docs/adr/0005-jackson-bom-override.md`.
