package com.awap.organization.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Cutoff arithmetic and guards of the platform retention window (issue #534). */
class AuditRetentionPolicyTest {

  private static final Instant NOW = Instant.parse("2026-12-11T00:00:00Z");

  @Test
  void cutoffIsExactlyTheWindowBeforeNow() {
    AuditRetentionPolicy policy = new AuditRetentionPolicy(Duration.ofDays(400));

    assertThat(policy.platformCutoff(NOW)).isEqualTo(Instant.parse("2025-11-06T00:00:00Z"));
    assertThat(policy.platformRetention()).isEqualTo(Duration.ofDays(400));
  }

  @Test
  void aRowAtTheCutoffIsKeptAndOneSecondOlderIsNot() {
    AuditRetentionPolicy policy = new AuditRetentionPolicy(Duration.ofDays(400));
    Instant cutoff = policy.platformCutoff(NOW);

    assertThat(policy.mayPurge(cutoff, NOW)).isFalse();
    assertThat(policy.mayPurge(cutoff.minusSeconds(1), NOW)).isTrue();
  }

  @Test
  void aZeroWindowIsRejected() {
    assertThatThrownBy(() -> new AuditRetentionPolicy(Duration.ZERO))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("positive");
  }

  @Test
  void aNegativeWindowIsRejected() {
    assertThatThrownBy(() -> new AuditRetentionPolicy(Duration.ofDays(-1)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("positive");
  }

  @Test
  void theWindowIsMandatory() {
    assertThatThrownBy(() -> new AuditRetentionPolicy(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("mandatory");
  }
}
