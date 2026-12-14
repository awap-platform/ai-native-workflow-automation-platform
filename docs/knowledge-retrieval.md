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
and evaluation gates run without an external provider.

`HttpEmbeddingVectorizer` (`http-embedding`, `version = model`) is the opt-in learned provider from
ADR-0021 Option B (issue 549). It calls an OpenAI-compatible `/embeddings` endpoint in batches,
retries transient failures, redacts PII before sending, caches by text hash + provider id + version,
enforces a per-tenant daily token budget and opens a circuit breaker after repeated failures. Only
tenants in `awap.knowledge.embedding.allowed-tenants` use it; every degraded path (not enabled,
budget exhausted, breaker open, provider error, invalid response) falls back to the lexical
vectorizer and increments `awap.knowledge.embedding.fallback{reason}`.

`awap.knowledge.retrieval.provider` (default `local-hashed-bow`) selects the bean and is validated at
startup: a value that does not match the injected vectorizer's `id()` fails closed, so a typo cannot
silently select the wrong index semantics.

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

## Semantic-only queries (issue 549, ADR-0021 Option B)

`ai-layer/eval/knowledge_retrieval_semantic.v1.json` is the semantic slice: a query whose target
shares no token (for example "vacation days" against a document that says "izin"). The hashed
bag-of-words vectorizer scores Recall@2 = 0, MRR = 0 and nDCG@2 = 0 on it; that is its documented
behaviour and `KnowledgeHybridSearchTest.aSemanticOnlyQueryHasNoMatchWithTheLexicalVectorizer`
still pins it.

Option B (`http-embedding`, enabled with
`awap.knowledge.retrieval.provider=http-embedding` plus an allowlisted tenant) closes the gap. After
a human relevance review the fixture records the provider's expected top-2 results (leave-policy +
hr-handbook, expense-policy + finance-faq, security-standard + it-faq) and is now gated in CI with
the standard thresholds (Recall ≥ 0.90, Precision ≥ 0.60, MRR ≥ 0.90, nDCG ≥ 0.85):

| Fixture | Recall@2 | Precision@2 | MRR | nDCG@2 |
|---|---|---|---|---|
| `knowledge_retrieval_graded.v1.json` (token overlap) | 1.00 | 0.67 | 1.00 | 1.00 |
| `knowledge_retrieval_semantic.v1.json` (no shared token, learned provider) | 1.00 | 1.00 | 1.00 | 1.00 |

The default provider stays `local-hashed-bow`; switching providers changes `vectorizerId`/
`vectorizerVersion` on every vector, so a reindex through the alias migration below is required.

## Vectorizer metrics

| Metric | Meaning |
|---|---|
| `awap.knowledge.embedding.duration` | Time spent vectorizing a chunk or a query |
| `awap.knowledge.embedding.failures{reason}` | Vectorization failures (`invalid`, `provider`) |
| `awap.knowledge.embedding.fallback{reason}` | Learned provider fell back to lexical (`not-enabled`, `budget`, `circuit-open`, `provider-error`) |
| `awap.knowledge.embedding.cache{result}` | Provider cache hits and misses (`hit`/`miss`) |
| `awap.knowledge.embedding.requests{outcome}` | Provider HTTP outcomes (`success`/`failure`) |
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

`scripts/knowledge-reindex.mjs` implements blue/green reindexing and is the only supported way to
change this mapping:

1. `PUT /<new-index>` (matches `awap-knowledge*`, so the template applies the new mapping).
2. `POST /_reindex?wait_for_completion=true&refresh=true` from the live alias, with the rename script
   below when the vector field changed name.
3. Only after a zero-failure response, one atomic `POST /_aliases` that removes the alias from the
   **concrete** indices behind it and adds it to the new index.

Two details matter in a real cluster (both were found by running the migration against OpenSearch,
issue 542):

- **`remove` needs a concrete index.** Sending the alias name to `_aliases` is a `400`; the script
  resolves `GET /_cat/aliases/<alias>` first and removes every index it finds.
- **`dynamic: strict` rejects the old field name.** The new template has no `embedding` property, so
  a plain copy fails every document. Pass
  `--rename-field embedding:lexical_vector`, which adds a Painless script that moves
  `ctx._source.embedding` to `ctx._source.lexical_vector` (same dimension, so the vector survives
  byte for byte).

If creation or reindex fails, the old alias is untouched.

```bash
# 1. See exactly what would happen. Sends no request.
node scripts/knowledge-reindex.mjs --endpoint http://localhost:9200 \
  --source awap-knowledge --target awap-knowledge-2026-12 --alias awap-knowledge \
  --rename-field embedding:lexical_vector --dry-run

# 2. Run it and keep the evidence document.
node scripts/knowledge-reindex.mjs --endpoint https://opensearch.internal:9200 \
  --source awap-knowledge --target awap-knowledge-2026-12 --alias awap-knowledge \
  --rename-field embedding:lexical_vector --evidence knowledge-migration-2026-12.json
```

Safety rails:

- `--dry-run` prints the ordered request plan (create, reindex + script, alias swap) and mutates
  nothing.
- Only local endpoints (`localhost`, `127.0.0.1`, `::1`, `opensearch`, `awap-opensearch`) may be
  mutated without `--allow-remote`; anything else is refused so a mistyped `--endpoint` cannot hit
  production.
- `--evidence <file>` writes the proof: alias, previous and target index, the alias targets read
  back from the cluster, the document count, the mapping field list (so `lexical_vector` is present
  and `embedding` is gone) and the failure count.

Rollback is the same alias switch in reverse: point the alias at the previous index (kept read-only
for the window). Lexical search keeps working there; the vector branch is off until the next
migration, which is why the window is short.

### Recorded evidence

The migration now runs against a real cluster in CI: the `End-to-End Tests` job points
`scripts/test/knowledge-reindex.integration.test.mjs` at the Compose OpenSearch
(`OPENSEARCH_URL=http://localhost:9200`) and uploads the evidence artifact. That suite creates a
legacy index with `embedding`, indexes documents, runs the same script an operator runs, then reads
the cluster back: alias target, document count, mapping fields, a kNN query on `lexical_vector`, a
failing reindex that must leave the alias untouched, and a rollback.

Recorded run — local OpenSearch 2.19.8 container, 2026-12-13, three documents:

```json
{
  "alias": "awap-knowledge-mig2026",
  "previousIndex": "awap-knowledge-mig2026",
  "targetIndex": "awap-knowledge-mig2026-new",
  "aliasTargets": ["awap-knowledge-mig2026-new"],
  "documentCount": 3,
  "fields": [
    "chunkIndex", "content", "fileId", "format", "lexical_vector", "tenantId",
    "title", "vectorizerId", "vectorizerVersion", "version"
  ],
  "failures": 0
}
```

`knn(lexical_vector, k=3)` through the alias returned all three documents, and the tenant filter
inside the kNN query still returned exactly the three tenant-scoped chunks. Tests:
`scripts/test/knowledge-reindex.test.mjs` (payloads, dry-run, evidence, endpoint guard, failure
paths) and `scripts/test/knowledge-reindex.integration.test.mjs` (real cluster; skipped without
`OPENSEARCH_URL`).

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
| `awap.knowledge.retrieval.provider` | `local-hashed-bow` | `local-hashed-bow` or `http-embedding`; must match the injected vectorizer's `id()`; validated at startup. |
| `awap.knowledge.embedding.endpoint` | empty | OpenAI-compatible `/embeddings` URL (required for `http-embedding`). |
| `awap.knowledge.embedding.api-key` | empty | Provider bearer token; never logged. |
| `awap.knowledge.embedding.model` | `text-embedding-v1` | Model name; also stored as `vectorizerVersion`. |
| `awap.knowledge.embedding.batch-size` | `16` | Inputs per provider request. |
| `awap.knowledge.embedding.max-attempts` / `backoff-ms` | `2` / `100` | Retry count and linear backoff. |
| `awap.knowledge.embedding.timeout-ms` / `connect-timeout-ms` | `3000` / `2000` | Provider request and connect timeouts. |
| `awap.knowledge.embedding.tenant-budget-tokens-per-day` | `100000` | Per-tenant daily token budget before lexical fallback. |
| `awap.knowledge.embedding.allowed-tenants` | empty | Comma-separated tenant UUIDs opted in to the learned provider. |
| `awap.knowledge.embedding.cache-max-entries` | `256` | LRU cache size for (text hash, provider, version). |
| `awap.knowledge.embedding.circuit-failure-threshold` / `circuit-open-ms` | `3` / `30000` | Circuit breaker threshold and open window. |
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
