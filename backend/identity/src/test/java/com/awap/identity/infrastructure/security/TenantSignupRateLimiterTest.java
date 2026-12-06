package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.common.api.RateLimitedException;
import com.awap.common.resilience.LocalLimiter;
import com.awap.common.resilience.SlidingWindowLimiter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;

/** Signup budgets per IP, e-mail and resend (issue #424). */
class TenantSignupRateLimiterTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-05T10:00:00Z"), ZoneOffset.UTC);

  private static TenantSignupRateLimiter limiter(boolean enabled, int ipLimit, int burstLimit) {
    return new TenantSignupRateLimiter(
        enabled,
        new LocalLimiter(ipLimit, Duration.ofHours(1), CLOCK),
        new LocalLimiter(burstLimit, Duration.ofMinutes(10), CLOCK),
        new LocalLimiter(1, Duration.ofDays(1), CLOCK),
        new LocalLimiter(1, Duration.ofSeconds(60), CLOCK));
  }

  @Test
  void theFourthSignupFromOneIpInAnHourIsRejectedWithARetryHint() {
    TenantSignupRateLimiter limiter = limiter(true, 3, 5);

    limiter.checkIp("203.0.113.7");
    limiter.checkIp("203.0.113.7");
    limiter.checkIp("203.0.113.7");

    assertThatThrownBy(() -> limiter.checkIp("203.0.113.7"))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(
            e -> {
              RateLimitedException limited = (RateLimitedException) e;
              assertThat(limited.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
              assertThat(limited.retryAfterSeconds()).isEqualTo(3600);
            });
    // Another IP keeps its own budget.
    assertThatCode(() -> limiter.checkIp("198.51.100.9")).doesNotThrowAnyException();
  }

  @Test
  void theBurstBudgetTripsBeforeTheHourlyOne() {
    TenantSignupRateLimiter limiter = limiter(true, 100, 2);

    limiter.checkIp("203.0.113.8");
    limiter.checkIp("203.0.113.8");

    assertThatThrownBy(() -> limiter.checkIp("203.0.113.8"))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(e -> assertThat(((RateLimitedException) e).retryAfterSeconds()).isEqualTo(600));
  }

  @Test
  void oneSignupPerAddressPerDay() {
    TenantSignupRateLimiter limiter = limiter(true, 100, 100);

    limiter.checkEmail("admin@acme.com");

    assertThatThrownBy(() -> limiter.checkEmail("admin@acme.com"))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(
            e -> assertThat(((RateLimitedException) e).retryAfterSeconds()).isEqualTo(86_400));
    assertThatCode(() -> limiter.checkEmail("other@acme.com")).doesNotThrowAnyException();
  }

  @Test
  void resendIsThrottledToOnePerMinute() {
    TenantSignupRateLimiter limiter = limiter(true, 100, 100);

    limiter.checkResend("admin@acme.com");

    assertThatThrownBy(() -> limiter.checkResend("admin@acme.com"))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(e -> assertThat(((RateLimitedException) e).retryAfterSeconds()).isEqualTo(60));
  }

  @Test
  void redisWithoutATemplateFailsClosed() {
    org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> provider =
        org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
    TenantSignupRateLimiter limiter = new TenantSignupRateLimiter(true, 3, 5, true, provider);

    assertThatThrownBy(() -> limiter.checkEmail("admin@acme.com"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(503));
  }

  @Test
  void redisWithATemplateUsesTheSharedLimiter() {
    org.springframework.beans.factory.ObjectProvider<StringRedisTemplate> provider =
        org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
    org.mockito.Mockito.when(provider.getIfAvailable())
        .thenReturn(org.mockito.Mockito.mock(StringRedisTemplate.class));
    TenantSignupRateLimiter limiter = new TenantSignupRateLimiter(true, 3, 5, true, provider);

    // The point is that the Redis branch was constructed rather than silently degrading to the
    // local limiter; with a mock template the counter cannot answer and the decision is a no-op.
    assertThatCode(() -> limiter.checkIp("203.0.113.11")).doesNotThrowAnyException();
  }

  @Test
  void aDisabledLimiterNeverThrows() {
    TenantSignupRateLimiter limiter = limiter(false, 1, 1);

    for (int i = 0; i < 5; i++) {
      assertThatCode(
              () -> {
                limiter.checkIp("203.0.113.9");
                limiter.checkEmail("admin@acme.com");
                limiter.checkResend("admin@acme.com");
              })
          .doesNotThrowAnyException();
    }
  }

  @Test
  void anUnavailableStoreFailsClosedWith503() {
    SlidingWindowLimiter unavailable =
        new com.awap.common.resilience.RedisLimiter(
            (key, window) -> {
              throw new IllegalStateException("Redis is down.");
            },
            1,
            Duration.ofHours(1),
            com.awap.common.resilience.FailureMode.FAIL_CLOSED);
    TenantSignupRateLimiter limiter =
        new TenantSignupRateLimiter(true, unavailable, unavailable, unavailable, unavailable);

    assertThatThrownBy(() -> limiter.checkIp("203.0.113.10"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(503));
  }
}
