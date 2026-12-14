# ADR-0021: Lexical hashed vectors, not RAG embeddings

- **Status:** Accepted (Option A); Option B delivered in issue 549
- **Date:** 2026-12-08 (Option B addendum: 2026-12-14)
- **Related:** issue #293 (knowledge pipeline), issue #435 (this decision), issue 549 (Option B), `docs/knowledge-retrieval.md`

## Context

`LocalHashEmbeddingProvider` was described as an embedding provider and fed the OpenSearch
`knn_vector` field that the "hybrid retrieval" pipeline and the graded retrieval gates depend on.
It is a signed **hashed bag-of-words projection**: tokens are hashed into a fixed number of
dimensions with `String.hashCode()` and L2-normalized.

Consequences of that gap:

- collisions across the vocabulary are frequent and uncontrolled;
- it captures token overlap, not meaning ("izin" and "tatil" are as unrelated as random tokens);
- the graded Recall@k / MRR / nDCG numbers therefore measure lexical overlap presented as vector
  retrieval;
- three documents disagreed about what exists: the README said "RAG: not implemented", while an
  embedding pipeline, a vector field and retrieval metrics did exist.

## Decision

**Option A: name it what it is.** We keep the hashed vectorizer for now and stop presenting it as
a semantic embedding model:

1. `EmbeddingProvider` → `TextVectorizer`; `LocalHashEmbeddingProvider` →
   `HashedBagOfWordsVectorizer` (`id = local-hashed-bow`, `version = v1`).
2. The OpenSearch field `embedding` → `lexical_vector`; the stored provider metadata
   `embeddingModel`/`embeddingVersion` → `vectorizerId`/`vectorizerVersion`.
3. Retrieval is documented as **lexical + hashed hybrid**, and the README capability row is
   `Partial` with that exact description.
4. The graded metrics stay, relabelled as lexical-quality metrics.
5. `awap.knowledge.retrieval.provider` (default `local-hashed-bow`) is validated at startup: a
   configuration that names a provider the injected vectorizer is not fails closed.

Option B (a real embedding model behind the same interface, batched, cached, budgeted, stored with
`provider_id`/`version` and reindexed behind the alias switch) remains open and is the trigger for
the next step; it is not delivered here.

## Measured comparison (not an opinion)

Run with `ai-layer/eval/retrieval_metrics.py`, k=2:

| Fixture | Queries | Recall@2 | Precision@2 | MRR | nDCG@2 |
|---|---|---|---|---|---|
| `knowledge_retrieval_graded.v1.json` (token overlap with the target) | 3 | 1.00 | 0.67 | 1.00 | 1.00 |
| `knowledge_retrieval_semantic.v1.json` (no token shared with the target) | 3 | 0.00 | 0.00 | 0.00 | 0.00 |

The second row is the point: a query that means the same thing with different words scores zero.
That is the documented behaviour of this provider, not a bug to tune; the semantic fixture pins it.
Passing the semantic slice requires Option B.

```
cd ai-layer
uv run python -m eval.retrieval_metrics --fixture eval/knowledge_retrieval_graded.v1.json --k 2
uv run python -m eval.retrieval_metrics --fixture eval/knowledge_retrieval_semantic.v1.json --k 2
```

## Option B delivered (issue 549)

`HttpEmbeddingVectorizer` (`id = http-embedding`, `version = model name`) now implements
`TextVectorizer` behind `awap.knowledge.retrieval.provider=http-embedding`. The default remains
`local-hashed-bow`, so no deployment changes behaviour until it opts in. The provider adds:

- an OpenAI-compatible `/embeddings` transport with batching (`batch-size`), retries
  (`max-attempts`, `backoff-ms`) and PII redaction before any text leaves the trust boundary;
- per-tenant opt-in (`allowed-tenants`), a per-tenant daily token budget and an LRU cache keyed by
  text hash + provider id + version, so a cache hit never calls the provider or spends budget;
- a circuit breaker (`circuit-failure-threshold`, `circuit-open-ms`) and lexical fallback on every
  degraded path, counted by `awap.knowledge.embedding.fallback{reason}`;
- `vectorizerId`/`vectorizerVersion` stored with every vector, as Option A already required, so a
  provider switch is visible and forces a reindex through the alias migration.

The semantic fixture `ai-layer/eval/knowledge_retrieval_semantic.v1.json` was re-reviewed with the
provider's expected top-2 results and now passes the standard retrieval gate (Recall/Precision/MRR/
nDCG = 1.0 at k=2), which CI checks with the graded fixture. The hashed vectorizer still scores
zero on that slice; passing it requires selecting the learned provider. Tests:
`HttpEmbeddingVectorizerTest` (contract, batching, cache, budget, retries, breaker, malformed
responses, PII redaction on the captured payload, configuration selection) and the retrieval
evaluation tests.

## Consequences and migration

- The field rename changes the mapping. An in-place mapping type change is not allowed; the
  migration is a blue/green reindex with `scripts/knowledge-reindex.mjs` (create target index,
  reindex from the live alias, switch the alias only after a zero-failure reindex) and the old
  index stays queryable for seven days. See `docs/knowledge-retrieval.md`.
- Every indexed vector is identifiable by `vectorizerId` + `vectorizerVersion`, so mixing providers
  in one index is detectable and a reindex is auditable.
- The name change is a breaking change for any external code that imported the old types; the
  repository ships its own callers and they are updated in the same change. There are no
  persisted vectors outside the OpenSearch index.
- `awap.knowledge.embedding.duration` and `awap.knowledge.embedding.failures{reason}` make
  vectorization cost and failures visible during the transition.

## Alternatives considered

- **Keep the name, document the limitation.** Rejected: the name is what integrators and the
  README rely on; the audit found the mismatch precisely because the name overpromised.
- **Option B now.** Rejected for this change: a learned model changes ranking, needs a budget,
  cache, provider/version-per-vector storage and a human relevance review, and the immediate defect
  is the false claim, not the missing model.
