package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class JwtDenylistTest {

  private ObjectProvider<StringRedisTemplate> provider(StringRedisTemplate template) {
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

  @Test
  void aDeniedJtiIsRejectedLocallyAndExpires() {
    JwtDenylist denylist = new JwtDenylist(provider(null));

    denylist.deny("jti-1", Instant.now().plusSeconds(60));
    assertThat(denylist.isDenied("jti-1")).isTrue();
    assertThat(denylist.localExpiry("jti-1")).isPresent();

    denylist.deny("jti-expired", Instant.now().minusSeconds(1));
    assertThat(denylist.isDenied("jti-expired")).isFalse();
  }

  @Test
  void redisStoresTheEntryWithItsRemainingTtl() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    JwtDenylist denylist = new JwtDenylist(provider(redis));

    denylist.deny("jti-2", Instant.now().plusSeconds(120));

    org.mockito.Mockito.verify(values).set(anyString(), anyString(), any(java.time.Duration.class));
  }

  @Test
  void redisLookupsCanRejectTokensAndFailClosed() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.hasKey(anyString())).thenReturn(true);
    JwtDenylist denylist = new JwtDenylist(provider(redis));

    assertThat(denylist.isDenied("jti-3")).isTrue();
    assertThat(denylist.check("jti-3")).isEqualTo(JwtDenylist.Lookup.DENIED);

    when(redis.hasKey(anyString())).thenThrow(new IllegalStateException("down"));
    assertThat(denylist.isDenied("jti-4")).isTrue();
    assertThat(denylist.check("jti-4")).isEqualTo(JwtDenylist.Lookup.UNAVAILABLE);
  }

  @Test
  void blankJtiValuesAreAlwaysAllowed() {
    JwtDenylist denylist = new JwtDenylist(provider(null));

    assertThat(denylist.check(null)).isEqualTo(JwtDenylist.Lookup.ALLOWED);
    assertThat(denylist.check("  ")).isEqualTo(JwtDenylist.Lookup.ALLOWED);
  }

  @Test
  void denyingNothingWhenTheJtiOrExpiryIsMissing() {
    JwtDenylist denylist = new JwtDenylist(provider(null));

    denylist.deny(null, Instant.now().plusSeconds(60));
    denylist.deny("  ", Instant.now().plusSeconds(60));
    denylist.deny("jti-null-expiry", null);

    assertThat(denylist.localExpiry("jti-null-expiry")).isEmpty();
  }

  @Test
  void anAlreadyExpiredTokenIsNotWrittenToRedis() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    JwtDenylist denylist = new JwtDenylist(provider(redis));

    denylist.deny("jti-past", Instant.now().minusSeconds(5));

    org.mockito.Mockito.verify(redis, org.mockito.Mockito.never()).opsForValue();
    assertThat(denylist.check("jti-past")).isEqualTo(JwtDenylist.Lookup.ALLOWED);
  }

  @Test
  void aRedisWriteFailureDoesNotBreakLogout() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    ValueOperations<String, String> values = mock(ValueOperations.class);
    when(redis.opsForValue()).thenReturn(values);
    org.mockito.Mockito.doThrow(new IllegalStateException("down"))
        .when(values)
        .set(anyString(), anyString(), any(java.time.Duration.class));
    JwtDenylist denylist = new JwtDenylist(provider(redis));

    denylist.deny("jti-write-failure", Instant.now().plusSeconds(60));

    assertThat(denylist.check("jti-write-failure")).isEqualTo(JwtDenylist.Lookup.DENIED);
  }

  @Test
  void anAbsentRedisEntryIsAllowed() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    when(redis.hasKey(anyString())).thenReturn(false);

    assertThat(new JwtDenylist(provider(redis)).check("jti-absent"))
        .isEqualTo(JwtDenylist.Lookup.ALLOWED);
  }

  @Test
  void redisCanBeDisabledWithoutLosingTheLocalDenylist() {
    StringRedisTemplate redis = mock(StringRedisTemplate.class);
    JwtDenylist denylist = new JwtDenylist(provider(redis), false);

    denylist.deny("jti-local", Instant.now().plusSeconds(60));

    assertThat(denylist.check("jti-local")).isEqualTo(JwtDenylist.Lookup.DENIED);
    assertThat(denylist.check("jti-other")).isEqualTo(JwtDenylist.Lookup.ALLOWED);
    org.mockito.Mockito.verify(redis, org.mockito.Mockito.never()).hasKey(anyString());
    org.mockito.Mockito.verify(redis, org.mockito.Mockito.never()).opsForValue();
  }
}
