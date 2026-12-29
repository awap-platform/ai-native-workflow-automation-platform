package com.awap.retention.application;

import com.awap.engine.application.ExecutionLogRetentionOverride;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Reads the tenant EXECUTION_LOG retention override for the execution log scheduler (654). */
@Component
public class TenantExecutionLogRetentionOverride implements ExecutionLogRetentionOverride {

  private final RetentionPolicyRepository repository;

  public TenantExecutionLogRetentionOverride(RetentionPolicyRepository repository) {
    this.repository = repository;
  }

  @Override
  public Integer daysFor(UUID tenantId) {
    return repository.findOverrideDays(tenantId, RetentionDataClass.EXECUTION_LOG);
  }
}
