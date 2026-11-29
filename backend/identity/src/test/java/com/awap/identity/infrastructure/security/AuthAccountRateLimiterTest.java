package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
}
