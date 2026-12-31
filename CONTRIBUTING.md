# Contributing to AWAP

Thank you for improving the AI-Native Workflow Automation Platform. This guide covers local setup
and the expectations for a pull request. The binding engineering rules live in
[`CLAUDE.md`](CLAUDE.md); this document points at them instead of repeating them. Changes to tenant
isolation, authentication, secrets or the AI tool boundary are reviewed by the owners listed in
[`CODEOWNERS`](CODEOWNERS). Report suspected vulnerabilities through [`SECURITY.md`](SECURITY.md),
never in a public issue.

## Setup

Prerequisites follow the fixed versions in [`COMPATIBILITY.md`](COMPATIBILITY.md): Java 25, Node.js
26, pnpm 12, Python 3.15 with `uv`, and Docker for the local stack.

```sh
pnpm install --frozen-lockfile
cd backend && ./mvnw -B clean verify
cd frontend && pnpm install --frozen-lockfile
cd ai-layer && uv sync --locked
```

`make up` starts the full stack (PostgreSQL, Redis, Kafka, MinIO, the AI layer and observability)
and seeds a local tenant; `make up-minimal` runs only the core services. Local defaults live in
`infra/docker-compose.yml`. Never commit real credentials, tokens or customer data: the local stack
uses synthetic values only.

## Branch naming

Create one branch per issue from the current `main`:

- `feat/<issue>-<short-slug>` for a feature, capability or documentation delivery,
- `fix/<issue>-<short-slug>` for a defect, compliance or CI repair,
- `chore/<issue>-<short-slug>` for maintenance.

Never commit on `main`. `main` accepts changes only through a pull request that passes the required
status checks recorded in [`docs/repository-governance.md`](docs/repository-governance.md).

## Commit messages

Commits follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/):
`<type>[(scope)][!]: <description>` with a lowercase type (`feat`, `fix`, `docs`, `refactor`, `test`,
`chore`, `ci`, `build`, `perf`, `style`, `revert`). Write messages in English, keep body lines at
100 characters or fewer, and mark a breaking change with `!` and a `BREAKING CHANGE:` footer. The
repository is squash-merged, so the pull request title becomes the permanent commit subject.

## Pull request checklist

- Link the issue with a closing keyword (`Closes #123`) when the change delivers it completely.
- Keep one concern per pull request, rebase on the current `main` and resolve conflicts locally.
- Add or update the tests that prove the behaviour change.
- Run the gates for every area you touched and paste the commands and results in the description.
- Update documentation, migrations and generated files in the same pull request.
- Confirm that no secrets, tokens or personal data are committed.
- Wait for every required check to pass; do not merge with a red or pending check.

## Tests

Run the gates for the areas you change before pushing:

- Backend: `cd backend && ./mvnw -B clean verify` and `./mvnw -B spotless:check`.
- Frontend: `cd frontend && pnpm typecheck && pnpm lint && pnpm exec jest --runInBand --coverage`.
- AI layer: `cd ai-layer && uv run ruff check . && uv run ruff format --check . && uv run pytest`.
- Repository guards: `node scripts/check-docs-drift.mjs`, `node scripts/check-doc-links.mjs`,
  `node scripts/check-file-size.mjs --check`, and `node --test`.

Changed Java and TypeScript lines must stay at 100% coverage, and a new Node or Python helper needs
tests for every line and branch. A new Node test file runs in CI only when an existing workflow step
names it, so wire it into the matching job. The job list and gate contracts are documented in
[`docs/ci-gates.md`](docs/ci-gates.md).

## Documentation

Documentation mirrors the code in the same pull request. Update the reference table, runbook or
guide that describes the changed behaviour, and run the documentation guards. Recorded decisions
live in [`docs/adr/`](docs/adr/); a change that contradicts one updates the record or adds a new ADR.
Compliance records (ISO 27001, KVKK/GDPR, penetration test) follow the update policy in
[`docs/compliance/README.md`](docs/compliance/README.md).

## Database migrations

Flyway migrations live in `backend/identity/src/main/resources/db/migration`. Check the highest
`V<N>__*.sql` before naming a new file: two migrations with the same version fail at runtime. Never
edit a shipped migration, because its checksum is validated in every environment; ship a new version
with `CREATE OR REPLACE FUNCTION`. Declare `VARCHAR(n)` for JPA `String` columns, because Hibernate
schema validation rejects `CHAR(n)` (`bpchar`). Qualify row-level security policies with the
effective user so a tenant path cannot inherit an admin policy. Cover every migration that changes a
JPA-mapped table with a PostgreSQL integration test.
