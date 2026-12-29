package com.awap.retention.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Valid policy windows, bounds and the half-open expiry boundary (issue 654). */
class RetentionPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");

  @Test
  void acceptsValidPerClassPoliciesAndComputesTheBoundary() {
    RetentionPolicy policy = new RetentionPolicy(RetentionDataClass.TASK, 30);

    assertThat(policy.retentionDays()).isEqualTo(30);
    assertThat(policy.cutoff(NOW)).isEqualTo(Instant.parse("2026-11-29T03:30:00Z"));
    assertThat(policy.dataClass().defaultRetentionDays()).isEqualTo(365);
    assertThat(RetentionDataClass.EXECUTION_LOG.defaultRetentionDays()).isEqualTo(7);
  }

  @Test
  void keepsARowExactlyAtTheWindowBoundary() {
    RetentionPolicy policy = new RetentionPolicy(RetentionDataClass.WORKFLOW_INSTANCE, 10);
    Instant cutoff = policy.cutoff(NOW);

    assertThat(policy.isExpired(cutoff, NOW)).isFalse();
    assertThat(policy.isExpired(cutoff.plusSeconds(1), NOW)).isFalse();
    assertThat(policy.isExpired(cutoff.minusSeconds(1), NOW)).isTrue();
  }

  @Test
  void rejectsZeroNegativeAndOverLimitRetention() {
    assertThatThrownBy(() -> new RetentionPolicy(RetentionDataClass.TASK, 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("between 1 and 3650");
    assertThatThrownBy(() -> new RetentionPolicy(RetentionDataClass.TASK, -5))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("between 1 and 3650");
    assertThatThrownBy(() -> new RetentionPolicy(RetentionDataClass.TASK, 3651))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("between 1 and 3650");
    assertThatThrownBy(() -> new RetentionPolicy(null, 10))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("mandatory");
  }
}
