package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

class AuthAccountRateLimiterTest {

  @Test
  void limitsOneAccountAcrossIpRotation() {
    AuthAccountRateLimiter limiter =
        new AuthAccountRateLimiter(true, 2, 900, (StringRedisTemplate) null, false);

    assertThatCode(() -> limiter.check("acme", "ada@example.com")).doesNotThrowAnyException();
    assertThatCode(() -> limiter.check("acme", "ada@example.com")).doesNotThrowAnyException();
    assertThatThrownBy(() -> limiter.check("acme", "ada@example.com"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> org.assertj.core.api.Assertions.assertThat(ex.status().value()).isEqualTo(429));
  }

  @Test
  void accountsAreIndependentAndTheLimiterCanBeDisabled() {
    AuthAccountRateLimiter limiter =
        new AuthAccountRateLimiter(true, 1, 900, (StringRedisTemplate) null, false);
    limiter.check("acme", "ada@example.com");

    assertThatCode(() -> limiter.check("acme", "grace@example.com")).doesNotThrowAnyException();
    AuthAccountRateLimiter disabled = AuthAccountRateLimiter.disabled();
    for (int attempt = 0; attempt < 25; attempt++) {
      disabled.check("acme", "ada@example.com");
    }
  }

  @Test
  void theRedisPathRejectsWhenTheBudgetIsExceeded() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(21L);
    AuthAccountRateLimiter limiter = new AuthAccountRateLimiter(true, 20, 900, redis, true);

    assertThatThrownBy(() -> limiter.check("acme", "ada@example.com"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> org.assertj.core.api.Assertions.assertThat(ex.status().value()).isEqualTo(429));
  }

  @Test
  void theRedisPathAllowsWithinBudget() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(20L);
    AuthAccountRateLimiter limiter = new AuthAccountRateLimiter(true, 20, 900, redis, true);

    assertThatCode(() -> limiter.check("acme", "ada@example.com")).doesNotThrowAnyException();
  }

  @Test
  void redisFailureAndAMissingRedisFailClosed() {
    StringRedisTemplate failure = mock(StringRedisTemplate.class);
    when(failure.execute(any(), anyList(), any(Object[].class)))
        .thenThrow(new IllegalStateException("down"));
    AuthAccountRateLimiter failing = new AuthAccountRateLimiter(true, 20, 900, failure, true);
    AuthAccountRateLimiter missing =
        new AuthAccountRateLimiter(true, 20, 900, (StringRedisTemplate) null, true);

    assertThatThrownBy(() -> failing.check("acme", "ada@example.com"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> org.assertj.core.api.Assertions.assertThat(ex.status().value()).isEqualTo(503));
    assertThatThrownBy(() -> missing.check("acme", "ada@example.com"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> org.assertj.core.api.Assertions.assertThat(ex.status().value()).isEqualTo(503));
  }
}
