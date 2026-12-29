package com.awap.engine.application;

import java.util.UUID;

/** Resolves a tenant override for the execution log retention window (issue 654). */
@FunctionalInterface
public interface ExecutionLogRetentionOverride {

  /** Override in days for the tenant, or null when the configured default applies. */
  Integer daysFor(UUID tenantId);
}
