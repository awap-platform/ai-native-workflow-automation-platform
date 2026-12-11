package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/** The refresh-idempotency window: hit, miss, outage and the disabled case (issue 532). */
class RefreshIdempotencyCacheTest {

  private static final UUID FAMILY = UUID.randomUUID();

  private static RefreshIdempotencyCache localOnly(long graceSeconds) {
    return new RefreshIdempotencyCache(mock(ObjectProvider.class), graceSeconds);
  }

  @SuppressWarnings("unchecked")
  private static StringRedisTemplate redis(ValueOperations<String, String> operations) {
    StringRedisTemplate template = mock(StringRedisTemplate.class);
    when(template.opsForValue()).thenReturn(operations);
    return template;
  }

  @Test
  void aRememberedTokenIsRecalledAndTheFirstValueWins() {
    RefreshIdempotencyCache cache = localOnly(10);

    cache.remember(FAMILY, "first-token");
    cache.remember(FAMILY, "second-token");

    assertThat(cache.recall(FAMILY)).contains("first-token");
    assertThat(cache.window()).isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  void anUnknownFamilyIsAMiss() {
    assertThat(localOnly(10).recall(FAMILY)).isEmpty();
    assertThat(localOnly(10).recall(null)).isEmpty();
  }

  @Test
  void unusableValuesAreIgnoredInsteadOfCached() {
    RefreshIdempotencyCache cache = localOnly(10);

    cache.remember(null, "token");
    cache.remember(FAMILY, null);
    cache.remember(FAMILY, "   ");

    assertThat(cache.recall(FAMILY)).isEmpty();
  }

  @Test
  void aZeroWindowDisablesTheCacheEntirely() {
    RefreshIdempotencyCache cache = RefreshIdempotencyCache.disabled();

    cache.remember(FAMILY, "token");

    assertThat(cache.recall(FAMILY)).isEmpty();
    assertThat(cache.window()).isZero();
  }

  @Test
  @SuppressWarnings("unchecked")
  void theTokenIsWrittenToRedisWithTheWindowAsTtl() {
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    StringRedisTemplate template = redis(operations);
    RefreshIdempotencyCache cache = new RefreshIdempotencyCache(template, Duration.ofSeconds(10));

    cache.remember(FAMILY, "token");

    verify(operations).setIfAbsent("auth:refresh-idem:" + FAMILY, "token", Duration.ofSeconds(10));
  }

  @Test
  @SuppressWarnings("unchecked")
  void aRedisOutageKeepsTheInProcessEntry() {
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    when(operations.setIfAbsent(anyString(), anyString(), any(Duration.class)))
        .thenThrow(new IllegalStateException("redis down"));
    when(operations.get(anyString())).thenThrow(new IllegalStateException("redis down"));
    StringRedisTemplate template = redis(operations);
    RefreshIdempotencyCache cache = new RefreshIdempotencyCache(template, Duration.ofSeconds(10));

    cache.remember(FAMILY, "token");

    assertThat(cache.recall(FAMILY)).contains("token");
  }

  @Test
  @SuppressWarnings("unchecked")
  void aRedisHitAnswersWhenTheInProcessEntryIsGone() {
    UUID otherFamily = UUID.randomUUID();
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    when(operations.get("auth:refresh-idem:" + otherFamily)).thenReturn("shared-token");
    RefreshIdempotencyCache cache = new RefreshIdempotencyCache(redis(operations), Duration.ofSeconds(10));

    assertThat(cache.recall(otherFamily)).contains("shared-token");
  }

  @Test
  @SuppressWarnings("unchecked")
  void aBlankRedisValueIsAMiss() {
    UUID otherFamily = UUID.randomUUID();
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    when(operations.get("auth:refresh-idem:" + otherFamily)).thenReturn(" ");
    RefreshIdempotencyCache cache = new RefreshIdempotencyCache(redis(operations), Duration.ofSeconds(10));

    assertThat(cache.recall(otherFamily)).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void anExpiredRedisEntryIsNotWrittenForANegativeWindow() {
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    RefreshIdempotencyCache cache = new RefreshIdempotencyCache(redis(operations), Duration.ZERO);

    cache.remember(FAMILY, "token");

    verify(operations, never()).setIfAbsent(anyString(), anyString(), any(Duration.class));
    assertThat(cache.recall(FAMILY)).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void aRedisReadFailureIsAMissInsteadOfAnError() {
    ValueOperations<String, String> operations = mock(ValueOperations.class);
    when(operations.get(anyString())).thenThrow(new IllegalStateException("redis down"));
    RefreshIdempotencyCache cache =
        new RefreshIdempotencyCache(redis(operations), Duration.ofSeconds(10));

    assertThat(cache.recall(UUID.randomUUID())).isEmpty();
  }
}
