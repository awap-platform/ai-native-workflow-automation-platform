package com.awap.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AiToolRateLimiterTest {

  @Test
  void allowsCallsWithinTheTenantBudgetAndRejectsTheNextOne() {
    AiToolRateLimiter limiter = new AiToolRateLimiter(2);
    UUID tenantId = UUID.randomUUID();

    assertThatCode(() -> limiter.check(tenantId)).doesNotThrowAnyException();
    assertThatCode(() -> limiter.check(tenantId)).doesNotThrowAnyException();
    assertThatThrownBy(() -> limiter.check(tenantId))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status().value()).isEqualTo(429);
              assertThat(ex.getMessage()).contains("rate limit");
            });
  }

  @Test
  void tenantsHaveIndependentBudgets() {
    AiToolRateLimiter limiter = new AiToolRateLimiter(1);

    assertThatCode(() -> limiter.check(UUID.randomUUID())).doesNotThrowAnyException();
    assertThatCode(() -> limiter.check(UUID.randomUUID())).doesNotThrowAnyException();
  }
}
