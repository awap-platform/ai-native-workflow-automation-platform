package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AuthRateLimitConfigGuardTest {

  @Test
  void productionWithoutRedisFailsStartup() {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles("prod");

    assertThatThrownBy(() -> new AuthRateLimitConfigGuard(environment, false))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("redis must be true");
  }

  @Test
  void productionWithRedisOrDevWithoutRedisStarts() {
    MockEnvironment production = new MockEnvironment();
    production.setActiveProfiles("prod");
    assertThatCode(() -> new AuthRateLimitConfigGuard(production, true)).doesNotThrowAnyException();

    MockEnvironment dev = new MockEnvironment();
    dev.setActiveProfiles("dev");
    assertThatCode(() -> new AuthRateLimitConfigGuard(dev, false)).doesNotThrowAnyException();
  }
}
