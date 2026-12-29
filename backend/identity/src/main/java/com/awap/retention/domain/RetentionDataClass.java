package com.awap.retention.domain;

/** Data classes covered by tenant-configurable retention (issue 654). */
public enum RetentionDataClass {
  WORKFLOW_INSTANCE(365),
  EXECUTION_LOG(7),
  FORM_SUBMISSION(365),
  TASK(365),
  TASK_COMMENT(365),
  ATTACHMENT(365);

  private final int defaultRetentionDays;

  RetentionDataClass(int defaultRetentionDays) {
    this.defaultRetentionDays = defaultRetentionDays;
  }

  /** Default window in days when the tenant has no override for this class. */
  public int defaultRetentionDays() {
    return defaultRetentionDays;
  }
}
