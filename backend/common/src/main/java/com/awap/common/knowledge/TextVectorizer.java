package com.awap.common.knowledge;

/**
 * Provider-neutral text-vectorizer SPI (issue #435).
 *
 * <p>The name is deliberate: the local implementation is a lexical (hashed bag-of-words)
 * vectorizer, not a semantic embedding model. A future semantic provider implements the same
 * interface.
 */
public interface TextVectorizer {

  /** Stable provider id, for example {@code local-hashed-bow}. */
  String id();

  /** Provider version stored with every vector so a reindex is auditable. */
  String version();

  int dimensions();

  /** Returns a finite, L2-normalized vector of {@link #dimensions()} elements. */
  float[] vectorize(String text);
}
