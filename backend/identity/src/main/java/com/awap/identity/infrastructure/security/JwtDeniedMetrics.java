package com.awap.identity.infrastructure.security;

import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.IncorrectClaimException;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.MissingClaimException;
import io.jsonwebtoken.PrematureJwtException;
import io.jsonwebtoken.UnsupportedJwtException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Counts access tokens rejected by the JWT filter, tagged by reason (issue #405). The metric is
 * exported by Micrometer as {@code awap_jwt_denied_total{reason=...}}; see the {@code
 * AwapJwtDeniedSpike} alert.
 */
@Component
public class JwtDeniedMetrics {

  static final String METRIC = "awap.jwt.denied";

  /** Issue 523: requests stopped (or refused) by the access-token denylist. */
  static final String DENYLIST_METRIC = "awap.auth.denylisted.requests";

  private final MeterRegistry registry;

  public JwtDeniedMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  public void record(String reason) {
    Counter.builder(METRIC)
        .description("Access tokens rejected by the JWT authentication filter, by reason")
        .tag("reason", reason)
        .register(registry)
        .increment();
  }

  /**
   * Counts a request the denylist decided on: {@code denied} for a revoked token, {@code
   * unavailable} when the denylist store could not answer (fail-closed). The outcome tag is the
   * alerting signal; the reason tag on the denied metric stays for the finer breakdown.
   */
  public void recordDenylistLookup(String outcome) {
    Counter.builder(DENYLIST_METRIC)
        .description("Access tokens checked against the denylist, by outcome")
        .tag("outcome", outcome)
        .register(registry)
        .increment();
  }

  /** Maps a parsing failure to a stable, low-cardinality reason tag (never token content). */
  static String classify(RuntimeException failure) {
    if (failure instanceof ExpiredJwtException) {
      return "expired";
    }
    if (failure instanceof PrematureJwtException) {
      return "not_yet_valid";
    }
    if (failure instanceof IncorrectClaimException incorrect) {
      return claimReason(incorrect.getClaimName());
    }
    if (failure instanceof MissingClaimException missing) {
      return claimReason(missing.getClaimName());
    }
    if (failure instanceof MalformedJwtException || failure instanceof UnsupportedJwtException) {
      return "malformed";
    }
    String message =
        failure.getMessage() == null ? "" : failure.getMessage().toLowerCase(Locale.ROOT);
    if (message.contains("unknown jwt key id")) {
      return "unknown_kid";
    }
    if (message.contains("signature") || message.contains("jws")) {
      return "bad_signature";
    }
    return "invalid";
  }

  private static String claimReason(String claimName) {
    return "aud".equalsIgnoreCase(claimName) ? "bad_audience" : "bad_issuer";
  }
}
