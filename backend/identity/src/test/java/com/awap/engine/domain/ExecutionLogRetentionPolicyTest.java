package com.awap.engine.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Retention window, batch bounds and half-open boundary semantics (issue 653). */
class ExecutionLogRetentionPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-29T03:15:00Z");

  @Test
  void acceptsAValidPolicyAndComputesTheCutoff() {
    ExecutionLogRetentionPolicy policy =
        new ExecutionLogRetentionPolicy(Duration.ofDays(7), 500, true);

    assertThat(policy.cutoff(NOW)).isEqualTo(NOW.minus(Duration.ofDays(7)));
    assertThat(policy.batchSize()).isEqualTo(500);
    assertThat(policy.archiveEnabled()).isTrue();
  }

  @Test
  void keepsARowExactlyAtTheBoundaryAndExpiresOnlyOlderRows() {
    ExecutionLogRetentionPolicy policy =
        new ExecutionLogRetentionPolicy(Duration.ofDays(7), 500, true);
    Instant cutoff = policy.cutoff(NOW);

    assertThat(policy.isExpired(cutoff, NOW)).isFalse();
    assertThat(policy.isExpired(cutoff.plusSeconds(1), NOW)).isFalse();
    assertThat(policy.isExpired(cutoff.minusNanos(1), NOW)).isTrue();
  }

  @Test
  void rejectsZeroNegativeAndOverLimitRetention() {
    assertThatThrownBy(() -> new ExecutionLogRetentionPolicy(Duration.ZERO, 500, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be positive");
    assertThatThrownBy(() -> new ExecutionLogRetentionPolicy(Duration.ofDays(-1), 500, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be positive");
    assertThatThrownBy(
            () ->
                new ExecutionLogRetentionPolicy(
                    ExecutionLogRetentionPolicy.MAX_RETENTION.plusDays(1), 500, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must not exceed");
    assertThatThrownBy(() -> new ExecutionLogRetentionPolicy(null, 500, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("mandatory");
  }

  @Test
  void rejectsOutOfRangeBatchSizes() {
    assertThatThrownBy(() -> new ExecutionLogRetentionPolicy(Duration.ofDays(7), 0, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("batch size");
    assertThatThrownBy(
            () ->
                new ExecutionLogRetentionPolicy(
                    Duration.ofDays(7), ExecutionLogRetentionPolicy.MAX_BATCH_SIZE + 1, true))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("batch size");
  }
}
