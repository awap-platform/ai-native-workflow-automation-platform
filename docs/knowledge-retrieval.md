# Knowledge retrieval: lexical vectors, hybrid search and evaluation (issue #293, #435)

Knowledge Search stores tenant-scoped chunks in `awap-knowledge*`. Lexical `multi_match` and kNN
results from a **lexical hashed vector** are fused with Reciprocal Rank Fusion (RRF); every query
and every source document is tenant-checked.

This is **not** semantic RAG. The vectorizer is a signed hashed bag-of-words projection: it
captures token overlap, not meaning, and hash collisions are uncontrolled. The decision and its
measured comparison are recorded in [ADR-0021](adr/0021-lexical-hashed-vectors.md).

## Index template

`backend/common/src/main/resources/opensearch/awap-knowledge-index-template.json` is applied by
`KnowledgeIndexProvisioner` at application start (idempotent, best effort, counted).

| Element | Value |
|---|---|
| Patterns / priority | `awap-knowledge*`, 200 |
| Shards / replicas | `awap.knowledge.index.shards` (1) / `.replicas` (1) |
| Analyzer | `knowledge_text` (standard + lowercase + asciifolding + English stop words) |
| Search analyzer | `knowledge_search` (no stop words, so short queries still match) |
| Vector | `lexical_vector` (`knn_vector`), dimension `awap.knowledge.vectorizer.dimensions` (256), HNSW/cosine, Lucene engine |
| Versioning fields | `vectorizerId`, `vectorizerVersion` |
| Mapping mode | `dynamic: strict` |

`awap-knowledge-ism-policy.json` deletes indices after 365 days and is applied to the same pattern.

## Vectorizers

`TextVectorizer` is the SPI: `id`, `version`, `dimensions`, `vectorize(text)`.

`HashedBagOfWordsVectorizer` (`local-hashed-bow`, `v1`) is a deterministic signed hashing
projection of tokens, L2-normalized. It is free, private and stable, so the mapping, hybrid pipeline
and evaluation gates run without an external provider. The interface allows a semantic provider to
be added without touching the search service.

`awap.knowledge.retrieval.provider` (default `local-hashed-bow`) is validated at startup: a value
that does not match the injected vectorizer's `id()` fails closed, so a typo cannot silently select
the wrong index semantics.

The provider id and version are stored with every vector (`vectorizerId`, `vectorizerVersion`). A
provider change therefore creates a new version, and a reindex is required; the old vectors remain
identifiable during the migration.

## Hybrid search and fusion

1. Lexical: `bool.filter(term tenantId) + multi_match(title^2, content)`.
2. Vector: `knn(lexical_vector, k=<limit>, filter(term tenantId))` when the query vector has signal.
3. Fusion: RRF with `k=60`; results are keyed by `fileId:chunkIndex`, so the same chunk from both
   branches accumulates both rank contributions.

Fallbacks:

- Vectorizer throws → lexical results only (`vector_fallback{reason="vectorizer-error"}`).
- Wrong vector length or non-finite values → lexical only (`reason="invalid-vector"`).
- Zero vector (no tokens) → lexical only (`reason="empty-vector"`).
- kNN request non-2xx → lexical only (`reason="status"`).
- OpenSearch unavailable → empty result, as before.

## PII redaction

`KnowledgePiiRedactor` masks emails (`[email]`) and phone numbers (`[phone]`) before chunking,
embedding and indexing. The vector and the stored text therefore never contain the raw value.

## Evaluation

`ai-layer/eval/retrieval_metrics.py` evaluates a graded fixture:
`ai-layer/eval/knowledge_retrieval_graded.v1.json` (grades: 3 exact, 2 useful, 1 supporting).

Metrics:

- Recall@k — relevant documents found / all relevant documents.
- Precision@k — relevant documents in the top k / k.
- MRR — reciprocal rank of the first relevant document.
- nDCG@k — graded gain `(2^grade - 1) / log2(rank + 1)`, normalized by the ideal ranking.

Gates: Recall ≥ 0.90, Precision ≥ 0.60, MRR ≥ 0.90, nDCG ≥ 0.85. CI runs:

```bash
cd ai-layer
uv run python -m eval.retrieval_metrics --fixture eval/knowledge_retrieval_graded.v1.json --k 2 --gate
```

Unit tests assert hand-computed values, fixture validity and gate failures.

## Semantic-only queries (documented limitation)

`ai-layer/eval/knowledge_retrieval_semantic.v1.json` pins the measured behaviour: a query whose
target shares no token (for example "vacation days" against a document that says "izin") scores
Recall@2 = 0, MRR = 0 and nDCG@2 = 0 with this vectorizer. That is not a tuning defect — the vector
is a hashed bag of words. Passing this slice requires a learned embedding provider (ADR-0021,
Option B). `KnowledgeHybridSearchTest.aSemanticOnlyQueryHasNoMatchWithTheLexicalVectorizer` pins
the same contract without a cluster, and the metrics are reported as lexical-quality metrics.

| Fixture | Recall@2 | Precision@2 | MRR | nDCG@2 |
|---|---|---|---|---|
| `knowledge_retrieval_graded.v1.json` (token overlap) | 1.00 | 0.67 | 1.00 | 1.00 |
| `knowledge_retrieval_semantic.v1.json` (no shared token) | 0.00 | 0.00 | 0.00 | 0.00 |

## Vectorizer metrics

| Metric | Meaning |
|---|---|
| `awap.knowledge.embedding.duration` | Time spent vectorizing a chunk or a query |
| `awap.knowledge.embedding.failures{reason}` | Vectorization failures (`invalid`, `provider`) |
| `awap.knowledge.search.vector_fallback{reason}` | Why the vector branch was skipped |

## Mapping migration (`embedding` → `lexical_vector`)

The field rename changes the mapping, so OpenSearch refuses an in-place type change. The migration
is blue/green, using the reindex script:

1. Deploy the code that reads and writes `lexical_vector`. On the old index the vector branch
   returns nothing (`empty-vector`/no hits) while lexical search keeps serving — degraded, not
   broken.
2. Create a new index (the template applies the new mapping), reindex from the live alias.
3. Switch the alias only after a zero-failure reindex; keep the old index for seven days and
   roll back with the same alias switch in reverse.

No persisted vectors live outside the index, so there is no second store to migrate. The rename is
a breaking change for external importers of the old types; the repository's callers ship in the
same change.

## Reindex and rollback

`scripts/knowledge-reindex.mjs` implements blue/green reindexing:

1. `PUT /<new-index>` (matches `awap-knowledge*`, so the template applies).
2. `POST /_reindex?wait_for_completion=true&refresh=true` from the live alias.
3. Only after a zero-failure response, `POST /_aliases` removes the alias from the old index and
   adds it to the new one in one atomic action.

If creation or reindex fails, the old alias is untouched. Run:

```bash
node scripts/knowledge-reindex.mjs \
  --endpoint http://localhost:9200 \
  --source awap-knowledge-2026-01 \
  --target awap-knowledge-2026-02
```

Rollback is the same alias switch in reverse (or re-run with the previous index as `--target`).
Unit tests in `scripts/test/knowledge-reindex.test.mjs` assert the request order, payloads and that
a failed reindex never calls the alias switch.

## End-to-end coverage (issue #308)

`KnowledgeAnalyticsE2ETest` runs the seeded-document journey on every pull request with a
deterministic in-memory OpenSearch transport: chunk counts, redacted index content, tenant-scoped
search, the analytics daily aggregate, percentiles and bottleneck for the search step, the
empty-index no-answer, the OpenSearch outage fallback and the analytics-sink outage isolation.

`KnowledgeAnalyticsOpenSearchIntegrationTest` repeats the indexing, search and analytics path
against a real OpenSearch container (Testcontainers, skipped when Docker is absent). It polls the
index with a bounded timeout instead of racing `refresh_interval`, asserts the real `tenantId`
filter, and proves the kNN branch is active. The index template sets `index.knn=true`; without that
setting OpenSearch rejects the `knn_vector` mapping and hybrid search silently degrades to lexical.

## Configuration

| Property | Default | Purpose |
|---|---|---|
| `awap.knowledge.index` | `awap-knowledge` | Alias/index searched and written. |
| `awap.knowledge.index.shards` | `1` | Template shard count. |
| `awap.knowledge.index.replicas` | `1` | Template replica count. |
| `awap.knowledge.vectorizer.dimensions` | `256` | Vector dimension; must match the template. |
| `awap.knowledge.retrieval.provider` | `local-hashed-bow` | Must match the injected vectorizer's `id()`; validated at startup. |
| `awap.knowledge.opensearch.endpoint` | `http://localhost:9200` | OpenSearch endpoint. |

A dimension change requires a new template and a reindex; the mismatch is visible as a kNN rejection
and is covered by the invalid-vector test path.

## Structured citations in the Copilot (Phase 9)

The Copilot response adds `citations[]` with `index`, `title`, `document_id`, `chunk_index` and
`score`, derived from the same bounded, tenant-filtered summary that produced the answer. The SPA
renders source cards and flags a successful knowledge answer with no citation. `NO_ANSWER` and
`LOW_CONFIDENCE` remain explicit outcomes; a low-confidence answer keeps its sources but requires
human review.

Citation coverage is limited to knowledge search. Tool-backed workflow, task and notification answers
reference their tool calls instead of document chunks.
