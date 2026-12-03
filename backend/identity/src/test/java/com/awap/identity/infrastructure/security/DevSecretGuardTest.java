package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/** Startup guard tests for the removed development JWT secrets (issue #419). */
class DevSecretGuardTest {

  private static final String COMPOSE_SECRET = "dev-only-local-secret-change-me-0123456789abcdef";
  private static final String FORMER_COMMITTED_SECRET =
      "dev-only-secret-0123456789abcdef0123456789abcdef";
  private static final String REAL_SECRET = "a".repeat(48);

  private static MockEnvironment environment(String appEnvironment, String secret) {
    MockEnvironment environment = new MockEnvironment();
    environment.setProperty("awap.environment", appEnvironment);
    environment.setProperty("awap.security.jwt.secret", secret);
    return environment;
  }

  private static DevSecretGuard guard(MockEnvironment environment) {
    return new DevSecretGuard(
        environment,
        new EnvironmentProperties(environment.getProperty("awap.environment", "local")));
  }

  @Test
  void refusesTheComposeDevSecretWhenTheDevProfileIsActiveOutsideLocal() {
    MockEnvironment environment = environment("prod", COMPOSE_SECRET);
    environment.setActiveProfiles("staging", "dev");

    assertThatThrownBy(() -> guard(environment).validate())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("JWT_SECRET");
  }

  @Test
  void refusesTheFormerCommittedSecretAsWell() {
    MockEnvironment environment = environment("prod", FORMER_COMMITTED_SECRET);
    environment.setActiveProfiles("DEV");

    assertThatThrownBy(() -> guard(environment).validate())
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void detectsDevThroughTheProfilePropertyWhenActiveProfilesAreEmpty() {
    MockEnvironment environment = environment("prod", COMPOSE_SECRET);
    environment.setProperty("spring.profiles.active", "staging,dev");

    assertThatThrownBy(() -> guard(environment).validate())
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void allowsALocalEnvironment() {
    MockEnvironment environment = environment("local", COMPOSE_SECRET);
    environment.setActiveProfiles("dev");

    assertThatCode(() -> guard(environment).validate()).doesNotThrowAnyException();
  }

  @Test
  void doesNotInspectTheSecretWhenTheDevProfileIsNotActive() {
    MockEnvironment environment = environment("prod", COMPOSE_SECRET);
    environment.setProperty("spring.profiles.active", "prod");

    assertThatCode(() -> guard(environment).validate()).doesNotThrowAnyException();
  }

  @Test
  void allowsARealSecretOutsideLocal() {
    MockEnvironment environment = environment("prod", REAL_SECRET);
    environment.setActiveProfiles("dev");

    assertThatCode(() -> guard(environment).validate()).doesNotThrowAnyException();
  }

  @Test
  void treatsABlankEnvironmentAsLocal() {
    MockEnvironment environment = environment("  ", COMPOSE_SECRET);
    environment.setActiveProfiles("dev");

    assertThatCode(() -> guard(environment).validate()).doesNotThrowAnyException();
    assertThat(new EnvironmentProperties(null).environment()).isEqualTo("local");
    assertThat(new EnvironmentProperties("").environment()).isEqualTo("local");
    assertThat(new EnvironmentProperties("staging").environment()).isEqualTo("staging");
  }
}
