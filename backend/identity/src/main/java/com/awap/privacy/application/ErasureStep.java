package com.awap.privacy.application;

/**
 * The ordered table steps of a subject erasure (issue 651). The declaration order is the execution
 * order and the order is safe: notifications are anonymised while the subject row still exists, and
 * the user row is removed after the rows that reference it.
 */
public enum ErasureStep {
  NOTIFICATIONS_ANONYMISED,
  REFRESH_TOKENS_DELETED,
  SSO_IDENTITIES_DELETED,
  TASK_COMMENTS_ANONYMISED,
  COPILOT_TURNS_DELETED,
  COPILOT_SESSIONS_ANONYMISED,
  USER_DELETED,
  AUDIT_ROWS_REDACTED,
  CACHES_EVICTED,
  INDEX_ENTRIES_DELETED
}
