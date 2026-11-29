package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.PrematureJwtException;
import io.jsonwebtoken.UnsupportedJwtException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

class JwtDeniedMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JwtDeniedMetrics metrics = new JwtDeniedMetrics(registry);

  @Test
  void recordsACounterTaggedWithTheReason() {
    metrics.record("revoked");
    metrics.record("revoked");

    assertThat(registry.get(JwtDeniedMetrics.METRIC).tag("reason", "revoked").counter().count())
        .isEqualTo(2.0);
  }

  @Test
  void classifyMapsEveryFailureToAStableReason() {
    assertThat(JwtDeniedMetrics.classify(new ExpiredJwtException(null, null, "expired")))
        .isEqualTo("expired");
    assertThat(JwtDeniedMetrics.classify(new PrematureJwtException(null, null, "early")))
        .isEqualTo("not_yet_valid");
    assertThat(
            JwtDeniedMetrics.classify(
                new IncorrectClaimException(null, null, "aud", "awap-api", "wrong audience")))
        .isEqualTo("bad_audience");
    assertThat(
            JwtDeniedMetrics.classify(
                new IncorrectClaimException(null, null, "iss", "awap-identity", "wrong issuer")))
        .isEqualTo("bad_issuer");
    assertThat(
            JwtDeniedMetrics.classify(
                new MissingClaimException(null, null, "aud", "awap-api", "missing")))
        .isEqualTo("bad_audience");
    assertThat(JwtDeniedMetrics.classify(new MalformedJwtException("malformed")))
        .isEqualTo("malformed");
    assertThat(JwtDeniedMetrics.classify(new UnsupportedJwtException("unsupported")))
        .isEqualTo("malformed");
    assertThat(JwtDeniedMetrics.classify(new IllegalArgumentException("Unknown JWT key id.")))
        .isEqualTo("unknown_kid");
    assertThat(JwtDeniedMetrics.classify(new RuntimeException("JWT signature does not match")))
        .isEqualTo("bad_signature");
    assertThat(JwtDeniedMetrics.classify(new RuntimeException("not a JWS")))
        .isEqualTo("bad_signature");
    assertThat(JwtDeniedMetrics.classify(new RuntimeException("boom"))).isEqualTo("invalid");
    assertThat(JwtDeniedMetrics.classify(new RuntimeException())).isEqualTo("invalid");
  }
}
