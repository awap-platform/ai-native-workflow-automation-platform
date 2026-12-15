# Backend module boundaries

- **Status:** Accepted (issue #181)
- **Decision record:** [ADR-001](adr/0001-monorepo-and-architecture-decisions.md)
- **Enforcement:** ArchUnit rules, Maven Enforcer, module dependency graph check

## Decision

The backend keeps **package-level layers** inside a small set of Maven modules.
ADR-001 is the single source of truth: the repository does **not** split into
`awap-domain`, `awap-application`, `awap-infrastructure` and `awap-interfaces`
Maven modules.

```
backend/
├── common/      shared kernel: RFC 7807 errors, API versioning, cross-module ports
└── identity/    deployable modular monolith
    └── com.awap.<module>/
        ├── domain/          entities, value objects, domain services (no framework logic)
        ├── application/     use cases, ports, transaction boundaries
        ├── infrastructure/  adapters, JPA repositories, external clients
        └── interfaces/      controllers, DTOs, event listeners
```

The target module graph is the current one: `common` is the only shared Maven
module, and every feature module lives as a package tree under `identity`.
Dependencies always point inward at the layer level:

```
interfaces -> application -> domain
infrastructure -> application -> domain
```

Cross-module calls are allowed only through application services or shared
contracts in `common`; a module must not reach into another module's
`infrastructure` or `interfaces` packages.

## Domain purity exception (documented)

Issue #199 and [ADR-0007](adr/0007-jpa-domain-entity-exception.md) make the
exception **narrow and time-boxed**. Only the classes named in
[`jpa-domain-exception.txt`](../backend/identity/src/test/resources/architecture/jpa-domain-exception.txt)
may carry JPA mapping annotations (`jakarta.persistence.Entity`, `Table`,
`Column`, ...) or the Spring Data / Hibernate mapping annotations. Every other
domain class fails ArchUnit if it imports them. The inventory is 48 classes and
the exception expires on **2027-06-30**; the migration plan is in ADR-0007.

The 38th entry is `com.awap.notification.domain.NotificationSuppression` (issue
#204): the bounce/complaint suppression list is a tenant-scoped, append-only
projection that the adapter writes and the dispatcher reads, so it is a durable
domain record rather than a transport detail.

The architecture gate therefore forbids **persistence machinery** in the domain
instead of all mapping annotations:

- `jakarta.persistence.EntityManager`, `EntityManagerFactory`, `Query`,
  `TypedQuery`, `EntityTransaction`, `Persistence`, `criteria.*`, metamodel
- `org.springframework.data.repository.*` and `org.springframework.data.jpa.*`
- `org.hibernate.*` **except** `org.hibernate.annotations.*`

Spring DI, web, security, transaction and context packages remain forbidden in
domain code; only `org.springframework.data.annotation.*` mapping annotations are
allowed **on the named exception classes**.

Adding a JPA-annotated domain class therefore requires: an ADR-0007 review, a
new line in the exception file, and an inventory entry in this document. A stale
entry, a class outside the list and an expired review date all fail the
`JpaDomainExceptionTest`.

Issue #424 added `com.awap.identity.domain.TenantVerificationToken`: the signup verification token
is a tenant-scoped, single-use, append-only record whose TTL and consumption must be enforced by the
database, so it is a durable domain record rather than a cache entry. Its raw value is never stored —
only the SHA-256 hash.

Issue #370 added `com.awap.form.domain.FormSchemaSnapshot`, an immutable
per-version schema row. It is part of the reviewed exception because the
submission history must read the schema the respondent actually answered.

Issue #372 added `com.awap.document.domain.MultipartUpload`, the resume token of a chunked
upload. It is part of the reviewed exception because the abort job and the completion path must
read the plan and the acknowledged parts back without a second lookup table.

Issue #371 added `com.awap.task.domain.TaskComment` and
`com.awap.task.domain.TaskAttachment`, the durable collaboration records behind
the task activity stream and scan-gated attachment list.

Phase 3 added the SSO records `com.awap.identity.domain.SsoProvider`,
`com.awap.identity.domain.SsoIdentity`, `com.awap.identity.domain.SsoAuthRequest` and
`com.awap.identity.domain.SsoAssertionReplay`: they are tenant-scoped (except the platform-wide
replay guard) durable configuration/state records whose uniqueness and expiry must be enforced by
the database. The client secret itself is never persisted — only the reference name.

## Engine decomposition (issue #410)

The workflow engine keeps the same package but is split by responsibility:
[ADR-0016](adr/0016-workflow-engine-decomposition.md) is the decision record.

- `WorkflowEngineService` is a facade with at most eight dependencies and no node-type logic.
- `WorkflowStartService`, `WorkflowTransitionService` and `WorkflowRecoveryService` own the use
  cases; they join the facade transaction with `REQUIRED` propagation.
- `NodeHandler` strategies are resolved by `NodeHandlerRegistry`; every `NodeType` maps to exactly
  one handler, duplicates fail startup and an unknown type fails closed with
  `WORKFLOW_INVALID_DEFINITION`.
- `WorkflowEngineCallbacks` implements `WorkflowEnginePort` (transitions, audit, outbox, saga), so
  the handlers and `TransitionResolver` never depend on the facade.

## Enforcement

| Gate | Location | Fails when |
|---|---|---|
| Domain has no Spring/JPA machinery | [`ModularArchitectureTest`](../backend/identity/src/test/java/com/awap/architecture/ModularArchitectureTest.java) | A domain class imports a forbidden framework package |
| Engine constructors stay small | [`EngineDecompositionArchitectureTest`](../backend/identity/src/test/java/com/awap/architecture/EngineDecompositionArchitectureTest.java) | A constructor in `engine.application` declares more than 12 parameters |
| Engine services are injected, not created | [`EngineDecompositionArchitectureTest`](../backend/identity/src/test/java/com/awap/architecture/EngineDecompositionArchitectureTest.java) | An engine `*Service` calls `new` on another engine `*Service` |
| JPA exception is narrow and current | [`JpaDomainExceptionTest`](../backend/identity/src/test/java/com/awap/architecture/JpaDomainExceptionTest.java) | An annotated domain class is not named in the exception, an entry is stale, or the review date has passed |
| Domain does not see outer layers | [`ModularArchitectureTest`](../backend/identity/src/test/java/com/awap/architecture/ModularArchitectureTest.java) | A domain class imports `application`, `infrastructure` or `interfaces` |
| Rules are not a no-op | [`ArchitectureRuleNegativeTest`](../backend/identity/src/test/java/com/awap/architecture/ArchitectureRuleNegativeTest.java) | A deliberately leaky fixture stops failing the rule |
| Split layer modules never appear | `maven-enforcer-plugin` in [`backend/pom.xml`](../backend/pom.xml) | A POM declares `awap-domain`, `awap-application`, `awap-infrastructure` or `awap-interfaces` |
| No new module cycle | [`scripts/module-dependency-graph.mjs`](../scripts/module-dependency-graph.mjs) | A cycle group is not in `scripts/module-cycles-baseline.json`, or a baseline entry is stale |

Run the checks locally:

```bash
cd backend
./mvnw -B verify
cd ..
node --test scripts/test/module-dependency-graph.test.mjs
node scripts/module-dependency-graph.mjs --check
node scripts/module-dependency-graph.mjs --dot > /tmp/awap-modules.dot
```

## Cycle migration debt

The current code base has one documented cycle group:

```
ai, engine, file, identity, organization, script, task, usage, webhook, workflow
```

Issue #371 added the `task -> file` edge (the attachment list copies the
document scan state), which pulls `file` into the same group. The edge is
recorded here rather than hidden: the follow-up is to expose the scan state
through a port owned by `task`, which removes the edge again.

The cycle is recorded in
[`scripts/module-cycles-baseline.json`](../scripts/module-cycles-baseline.json).
This is a ratchet, not an approval:

1. A **new** cycle group fails `--check`.
2. Fixing a cycle without pruning the baseline also fails `--check`, so the
   debt cannot silently reappear.
3. The target is an empty baseline. The migration plan is:
   - move shared event contracts (`NodeCompletedEvent`, outbox port) into
     `common`;
   - replace direct cross-module repository access with ports owned by the
     calling module;
   - move shared identity primitives (for example `Role`) into `common`;
   - delete each baseline entry as soon as its cycle is broken.

## File size budget (issue 432)

Java files are capped at 500 non-blank, non-comment lines (TypeScript/TSX 400, Python 500,
SQL migrations 300). The ratchet lives in
[`scripts/check-file-size.mjs`](../scripts/check-file-size.mjs) with the current debt in
[`scripts/file-size-baseline.json`](../scripts/file-size-baseline.json):

1. A **new** oversized file fails `--check`.
2. A baselined file may only shrink; growing it by one line fails.
3. Every entry names the refactor work package that owns it (`WP-11` backend, `WP-13`
   frontend, `WP-35` AI layer); a stale entry fails and must be removed with
   `--write-baseline`.

The budgets are a signal, not a goal: splitting a file artificially to satisfy the guard is
not a refactor.

Burn-down progress (issue 548, umbrella): the first burn-down PR removed three baseline entries
without changing behaviour — `ai-layer/eval/live_eval.py` split into runner + `live_judge.py` +
`live_report.py` (WP-35), `AdminConsoleService` moved its caller-role parsing and tenant-access
check into the shared `AuditConsoleAccess` helper (WP-11), and `frontend/lib/copilot.ts` extracted
`copilotRedaction.ts` (WP-13). The baseline fell from 33 to 30 entries; each moved block kept its
tests (and redaction gained coverage for the previously uncovered branches), and the ratchet
requires the next burn-down to only decrease from here.
