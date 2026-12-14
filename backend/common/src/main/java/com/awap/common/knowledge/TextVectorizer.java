package com.awap.common.knowledge;

import java.util.List;
import java.util.UUID;

/**
 * Provider-neutral text-vectorizer SPI (issue #435).
 *
 * <p>The name is deliberate: the local implementation is a lexical (hashed bag-of-words)
 * vectorizer, not a semantic embedding model. A learned provider ({@code http-embedding}, issue
 * 549) implements the same interface; the tenant-aware and batch defaults keep existing lexical
 * implementations unchanged.
 */
public interface TextVectorizer {

  /** Stable provider id, for example {@code local-hashed-bow}. */
  String id();

  /** Provider version stored with every vector so a reindex is auditable. */
  String version();

  int dimensions();

  /** Returns a finite, L2-normalized vector of {@link #dimensions()} elements. */
  float[] vectorize(String text);

  /** Tenant-aware variant so a provider can enforce a per-tenant budget and opt-in. */
  default float[] vectorize(UUID tenantId, String text) {
    return vectorize(text);
  }

  /** Batched variant used while indexing chunks; the default preserves per-text behaviour. */
  default float[][] vectorizeBatch(UUID tenantId, List<String> texts) {
    float[][] vectors = new float[texts.size()][];
    for (int index = 0; index < texts.size(); index += 1) {
      vectors[index] = vectorize(tenantId, texts.get(index));
    }
    return vectors;
  }
}
