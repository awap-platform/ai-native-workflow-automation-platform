package com.awap.identity.application;

import com.awap.identity.domain.RefreshToken;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Decides what a presented refresh token means (issue #423).
 *
 * <p>Rotation alone is not enough: if an attacker uses a stolen token first, both parties end up
 * with valid chains. A token family — one family per login — makes that visible: presenting an
 * already-rotated token outside a short grace window means the family is compromised, so every
 * token of the family is revoked and the user must log in again.
 *
 * <p>The grace window exists for the ordinary case of two browser tabs refreshing at the same time.
 * Inside the window the service re-issues a token in the same family and retires the previous
 * replacement instead of treating the request as an attack. The re-issued token has a new value
 * because only hashes are persisted server-side; it is not an error, the client simply gets a valid
 * token for the same session.
 */
@Service
public class RefreshTokenRotationService {

  private static final Logger LOGGER = LoggerFactory.getLogger(RefreshTokenRotationService.class);

  /** Metric name published for reuse detection; alert on any value above zero. */
  public static final String REUSE_METRIC = "awap_auth_refresh_reuse_total";

  /** Metric name published when a concurrent refresh was absorbed by the grace window. */
  public static final String GRACE_METRIC = "awap_auth_refresh_grace_reissue_total";

  private static final String UNKNOWN_TENANT = "unknown";

  private final RefreshTokenRepository repository;
  private final AccessTokenRevocation accessTokens;
  private final MeterRegistry meterRegistry;
  private final Duration graceWindow;
  private final Clock clock;

  @Autowired
  public RefreshTokenRotationService(
      RefreshTokenRepository repository,
      AccessTokenRevocation accessTokens,
      MeterRegistry meterRegistry,
      @Value("${awap.auth.refresh-grace-seconds:10}") long graceSeconds) {
    this(
        repository,
        accessTokens,
        meterRegistry,
        Duration.ofSeconds(Math.max(0L, graceSeconds)),
        Clock.systemUTC());
  }

  RefreshTokenRotationService(
      RefreshTokenRepository repository,
      AccessTokenRevocation accessTokens,
      MeterRegistry meterRegistry,
      Duration graceWindow,
      Clock clock) {
    this.repository = repository;
    this.accessTokens = accessTokens;
    this.meterRegistry = meterRegistry;
    this.graceWindow = graceWindow;
    this.clock = clock;
  }

  /**
   * True when a revoked token was rotated inside the grace window, i.e. this is most likely a
   * concurrent refresh from a second tab rather than a replay.
   */
  public boolean isGraceReissue(RefreshToken token) {
    if (token.getReplacedAt() == null || token.getReplacedBy() == null) {
      return false;
    }
    Instant now = clock.instant();
    if (token.getReplacedAt().isAfter(now)) {
      return false;
    }
    return Duration.between(token.getReplacedAt(), now).compareTo(graceWindow) <= 0;
  }

  /**
   * Retires the token and its replacement, then stores the new token of the same family.
   *
   * <p>Returns the number of retired tokens; a zero is not an error (the replacement may already
   * have been rotated by the other tab).
   */
  public void rotateWithinFamily(RefreshToken presented, RefreshToken replacement) {
    Instant now = clock.instant();
    repository.claimRotation(presented.getId(), replacement.getId(), now);
    if (presented.getReplacedBy() != null) {
      repository.claimRotation(presented.getReplacedBy(), replacement.getId(), now);
    }
    repository.save(replacement);
  }

  /**
   * Revokes every token of the family, denylists its still-valid access tokens and records the
   * compromise signal.
   *
   * <p>Revoking the refresh tokens alone left a stolen access token usable until it expired, which
   * the runbook had to describe as accepted risk (issue 523). The denylisted {@code jti} set is
   * read after the revocation, so no new access token can slip into the window.
   */
  public int revokeFamilyAfterReuse(RefreshToken token) {
    int revoked = repository.revokeFamily(token.getFamilyId(), true);
    int denylisted = denylistFamilyAccessTokens(token.getFamilyId());
    Counter.builder(REUSE_METRIC)
        .description("Refresh tokens presented after rotation outside the grace window")
        .tag("tenant", tenantTag(token.getTenantId()))
        .register(meterRegistry)
        .increment();
    // Security audit trail: identifiers only, never token material.
    LOGGER.warn(
        "Refresh token reuse detected: tenantId={} userId={} familyId={} revokedTokens={}"
            + " denylistedAccessTokens={}",
        token.getTenantId(),
        token.getUserId(),
        token.getFamilyId(),
        revoked,
        denylisted);
    return revoked;
  }

  /** Records that a concurrent refresh was absorbed instead of punished. */
  public void recordGraceReissue(RefreshToken token) {
    Counter.builder(GRACE_METRIC)
        .description("Concurrent refresh requests absorbed by the grace window")
        .tag("tenant", tenantTag(token.getTenantId()))
        .register(meterRegistry)
        .increment();
  }

  /** Revokes the whole family of a logged-out token without flagging a compromise. */
  public int revokeFamilyOnLogout(UUID familyId) {
    if (familyId == null) {
      return 0;
    }
    int revoked = repository.revokeFamily(familyId, false);
    denylistFamilyAccessTokens(familyId);
    return revoked;
  }

  /** Denies every access token of the family that still has lifetime left. */
  private int denylistFamilyAccessTokens(UUID familyId) {
    Instant now = clock.instant();
    int denied = 0;
    for (RefreshToken stored : repository.findFamilyAccessTokens(familyId)) {
      // An access token that already expired needs no entry: nothing would ever check it.
      if (stored.getAccessExpiresAt() != null && stored.getAccessExpiresAt().isAfter(now)) {
        accessTokens.deny(stored.getAccessJti().toString(), stored.getAccessExpiresAt());
        denied++;
      }
    }
    return denied;
  }

  public Duration graceWindow() {
    return graceWindow;
  }

  private static String tenantTag(UUID tenantId) {
    return tenantId == null ? UNKNOWN_TENANT : tenantId.toString();
  }
}
