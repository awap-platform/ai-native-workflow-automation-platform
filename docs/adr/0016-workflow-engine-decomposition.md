# ADR-0016: Decompose the workflow engine with a node handler registry

- **Status:** Accepted (issue #410)
- **Date:** 2026-11-30
- **Deciders:** Backend guild
- **Related:** [ADR-0004](0004-node-timeout-enforcement.md), [backend module boundaries](../backend-module-boundaries.md)

## Context

`WorkflowEngineService` had grown to 814 lines and a 20-argument constructor with three
constructors in total. Two of them existed only so tests could pass `null` for unrelated
collaborators, and the service instantiated `NodeExecutor` by hand. Node-type dispatch lived in a
growing `switch` inside `NodeExecutor`.

The result was not just style debt:

- adding a node type touched a 20-dependency constructor and a central switch;
- a `NullPointerException` in a new path only appeared at runtime because tests passed `null`;
- instance lifecycle, node execution and replay/recovery were mixed in one class;
- compile time and cognitive load grew with every workflow feature.

## Decision

1. **Node handlers are strategies.** `NodeHandler` exposes `type()`, `supportedTypes()` and
   `execute(NodeExecutionContext)`. One `@Component` per node type; type aliases (`PARALLEL` /
   `PARALLEL_GATEWAY`, `MERGE` / `MERGE_GATEWAY`, `DECISION` / `CONDITION`, `AI` / `AI_TASK`)
   share a handler through `supportedTypes()`.
2. **A registry routes by type.** `NodeHandlerRegistry` builds an unmodifiable `Map<NodeType,
   NodeHandler>` from the injected handlers. A duplicate mapping fails application startup; an
   unknown type fails closed with `WORKFLOW_INVALID_DEFINITION` and performs no writes.
3. **The engine is split by responsibility.** `WorkflowStartService` owns `start` /
   `startSubProcess` / idempotency replay, `WorkflowTransitionService` owns node completion,
   rejection, pause/resume and webhook callbacks, and `WorkflowRecoveryService` owns retry, replay,
   recover, fail and cancel. `WorkflowEngineService` is the public facade with eight dependencies.
4. **The port moved out of the facade.** `WorkflowEngineCallbacks` implements `WorkflowEnginePort`
   (state transitions, audit rows, outbox facts, saga steps). `NodeExecutor`, the handlers and
   `TransitionResolver` depend on the port instead of the facade, so there is no bean cycle and no
   hand-instantiated `NodeExecutor`.
5. **Timeout wiring stays a bean.** `NodeTimeoutGuard` and `NodeRuntime` are created by
   `EngineNodeRuntimeConfiguration`; the callbacks resolve the executor through a setter so the
   guard can depend on the port without a constructor cycle.
6. **Transactions do not move.** The facade keeps `@Transactional` on every public use case; the
   split services join the same transaction with `REQUIRED` propagation. Ordering of audit,
   saga and outbox writes is unchanged.
7. **ArchUnit enforces the budget.** No constructor in `engine.application` may declare more than
   twelve parameters, and no engine `*Service` may `new` another engine `*Service`.

## Consequences

- Adding a node type is a new `@Component NodeHandler`; the engine constructor and dispatcher do
  not change.
- The dispatcher is a lookup with a fail-closed default; the registry test pins one handler per
  `NodeType` and rejects duplicates.
- Replay determinism is preserved because the extract is mechanical: same state transitions, same
  audit/outbox ordering, same golden replay hashes.
- Tests build the real object graph (`EngineTestGraph`) instead of passing `null` collaborators to
  the facade; the node-executor characterisation tests were updated only at the construction site.
- PIT and coverage move with the classes: `NodeExecutionRunner` and the handlers join the engine
  mutation/coverage scope; the facade stays covered by the existing use-case tests.

## Alternatives considered

- **Keep one service and only extract the switch.** Rejected: the constructor and transaction mix
  were the actual pain, not only the switch.
- **Inject `WorkflowEnginePort` into the facade and services directly.** Rejected: the port would
  recreate the same cycle the split is meant to remove.
- **Lua/annotation-based handler discovery with reflection.** Rejected: explicit `List<NodeHandler>`
  injection keeps startup deterministic and duplicate detection trivial.
