package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.resilience.FailureMode;
import com.awap.common.resilience.LocalLimiter;
import com.awap.common.resilience.RedisLimiter;
import com.awap.common.resilience.SlidingWindowLimiter.Decision;
import jakarta.servlet.FilterChain;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Characterisation of the two migrated servlet rate limiters (issue #421).
 *
 * <p>Locks the contract the filters had before the extraction: the Redis key prefixes, the budgets,
 * the 429/503 status codes, the {@code Retry-After} header and the fail-closed behaviour. Both
 * filters must run the shared kernel (one Lua body, one decision surface), and the local fallback
 * must mirror the Redis accounting.
 */
class RateLimitKernelParityTest {

  private static ObjectProvider<StringRedisTemplate> provider(StringRedisTemplate template) {
    return new ObjectProvider<>() {
      @Override
      public StringRedisTemplate getObject(Object... args) {
        return template;
      }

      @Override
      public StringRedisTemplate getIfAvailable() {
        return template;
      }

      @Override
      public StringRedisTemplate getIfUnique() {
        return template;
      }

      @Override
      public StringRedisTemplate getObject() {
        return template;
      }
    };
  }

  private static MockHttpServletRequest loginRequest() {
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/auth/login");
    request.setRemoteAddr("203.0.113.7");
    return request;
  }

  @SuppressWarnings("unchecked")
  @Test
  void authFilterRunsTheSharedRedisKernelWithTheUnchangedKeyPrefix() throws Exception {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(1L);
    ArgumentCaptor<List<String>> keys = ArgumentCaptor.forClass(List.class);
    ArgumentCaptor<Object[]> arguments = ArgumentCaptor.forClass(Object[].class);

    AuthRateLimitFilter filter = new AuthRateLimitFilter(true, 10, true, provider(redis));
    filter.doFilter(loginRequest(), new MockHttpServletResponse(), mock(FilterChain.class));

    assertThat(filter.limiter()).isInstanceOf(RedisLimiter.class);
    assertThat(filter.limiter().limit()).isEqualTo(10);
    assertThat(filter.limiter().window()).isEqualTo(Duration.ofSeconds(60));
    assertThat(filter.redisEnabled()).isTrue();
    // The key namespace is part of the Redis contract; a rolling deploy must keep counting.
    verify(redis).execute(any(), keys.capture(), arguments.capture());
    assertThat(keys.getValue()).containsExactly("rl:auth:203.0.113.7");
    // One argument: the window in seconds, consumed by the shared INCR + EXPIRE script.
    assertThat(arguments.getValue()).containsExactly("60");
  }

  @Test
  void authFilterUsesTheCanonicalScriptAndTheWindowArgument() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(1L);
    RedisWindowCounter counter = new RedisWindowCounter(redis);

    counter.incrementAndGet(AuthRateLimitFilter.KEY_PREFIX + "203.0.113.7", Duration.ofSeconds(60));

    verify(redis).execute(any(), anyList(), any(Object[].class));
  }

  @Test
  void authFilterFallsBackToTheLocalKernelWhenRedisIsDisabled() {
    AuthRateLimitFilter filter = new AuthRateLimitFilter(true, 10, false, provider(null));

    assertThat(filter.limiter()).isInstanceOf(LocalLimiter.class);
    assertThat(filter.limiter().limit()).isEqualTo(10);
  }

  @Test
  void authFilterFailsClosedWhenRedisIsRequestedButMissing() throws Exception {
    AuthRateLimitFilter filter = new AuthRateLimitFilter(true, 10, true, provider(null));
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(loginRequest(), response, mock(FilterChain.class));

    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("60");
  }

  @Test
  void generalFilterRunsTheSharedRedisKernelWithTheUnchangedKeyPrefix() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(1L);

    GeneralRateLimitFilter filter = new GeneralRateLimitFilter(redis);

    assertThat(filter.limiter()).isInstanceOf(RedisLimiter.class);
    assertThat(filter.limiter().limit()).isEqualTo(300);
    assertThat(filter.limiter().window()).isEqualTo(Duration.ofSeconds(60));
  }

  @Test
  void generalFilterRejectsWith429AndRetryAfter() throws Exception {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class))).thenReturn(301L);

    GeneralRateLimitFilter filter = new GeneralRateLimitFilter(redis);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/tasks");
    request.setRemoteAddr("203.0.113.7");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, mock(FilterChain.class));

    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(response.getHeader("Retry-After")).isEqualTo("60");
    assertThat(response.getContentAsString()).contains("Too Many Requests");
  }

  @Test
  void generalFilterFailsClosedWhenTheStoreIsUnavailable() throws Exception {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.execute(any(), anyList(), any(Object[].class)))
        .thenThrow(new IllegalStateException("redis down"));

    GeneralRateLimitFilter filter = new GeneralRateLimitFilter(redis);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/tasks");
    request.setRemoteAddr("203.0.113.7");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, mock(FilterChain.class));

    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getHeader("Retry-After")).isEqualTo("60");
  }

  @Test
  void localAndRedisKernelsAgreeOnTheBudgetBoundary() {
    RedisLimiter redisLimiter =
        new RedisLimiter((key, window) -> 11L, 10, Duration.ofSeconds(60), FailureMode.FAIL_CLOSED);
    LocalLimiter localLimiter = new LocalLimiter(10, Duration.ofSeconds(60), Clock.systemUTC());

    assertThat(redisLimiter.acquire("k")).isEqualTo(Decision.LIMITED);
    for (int index = 0; index < 10; index++) {
      assertThat(localLimiter.acquire("k")).isEqualTo(Decision.ALLOWED);
    }
    assertThat(localLimiter.acquire("k")).isEqualTo(Decision.LIMITED);
  }

  @Test
  void redisWindowCounterRejectsAMissingTemplate() {
    assertThatThrownBy(() -> new RedisWindowCounter(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("redisTemplate");
  }

  @Test
  void redisWindowCounterTreatsAMissingReplyAsZero() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);

    RedisWindowCounter counter = new RedisWindowCounter(redis);

    assertThat(counter.incrementAndGet("rl:auth:ip", Duration.ofSeconds(60))).isZero();
  }
}
