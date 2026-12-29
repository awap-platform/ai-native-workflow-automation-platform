package com.awap.retention.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Adapter that exposes the tenant execution log override to the engine scheduler (issue 654). */
class TenantExecutionLogRetentionOverrideTest {

  @Test
  void readsTheExecutionLogOverrideOrReturnsNull() {
    RetentionPolicyRepository repository = mock(RetentionPolicyRepository.class);
    UUID tenant = UUID.randomUUID();
    when(repository.findOverrideDays(tenant, RetentionDataClass.EXECUTION_LOG)).thenReturn(21);
    TenantExecutionLogRetentionOverride override =
        new TenantExecutionLogRetentionOverride(repository);

    assertThat(override.daysFor(tenant)).isEqualTo(21);
  }
}
