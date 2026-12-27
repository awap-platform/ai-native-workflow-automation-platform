package com.awap.privacy.application;

import java.util.UUID;

/**
 * Caches and search indexes that hold copies of subject data and sit outside the relational tables
 * (issue 651). Each method returns the number of entries it removed so the erasure evidence records
 * what the side-effect step did.
 */
public interface SubjectErasureSideEffects {

  /** Evicts cached copies that can still reference the subject. */
  int evictCaches(UUID tenantId, UUID subjectId);

  /** Removes the subject's entries from the knowledge search index. */
  int deleteIndexEntries(UUID tenantId, UUID subjectId);
}
