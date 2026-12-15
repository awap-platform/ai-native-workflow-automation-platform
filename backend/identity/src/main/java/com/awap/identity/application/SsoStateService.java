package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.SsoAuthRequest;
import com.awap.identity.domain.SsoProtocol;
import com.awap.identity.infrastructure.SsoAuthRequestRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Creates and consumes one-time SSO authorization state. Only the SHA-256 hash of the state value
 * is stored; consumption is a conditional update so a replay or a concurrent callback is rejected.
 */
@Service
public class SsoStateService {

  /** Authorization state lives for ten minutes; an IdP login that takes longer must restart. */
  public static final Duration STATE_TTL = Duration.ofMinutes(10);

  private static final SecureRandom RANDOM = new SecureRandom();

  private final SsoAuthRequestRepository repository;
  private final Clock clock;

  @Autowired
  public SsoStateService(SsoAuthRequestRepository repository) {
    this(repository, Clock.systemUTC());
  }

  SsoStateService(SsoAuthRequestRepository repository, Clock clock) {
    this.repository = repository;
    this.clock = clock;
  }

  /** Persists a new authorization request and returns the opaque state sent to the IdP. */
  @Transactional
  public String create(
      UUID tenantId,
      UUID providerId,
      SsoProtocol protocol,
      String nonce,
      String codeVerifier,
      String requestId) {
    String state = randomToken(32);
    Instant now = clock.instant();
    SsoAuthRequest request =
        new SsoAuthRequest(
            sha256(state),
            tenantId,
            providerId,
            protocol,
            nonce,
            codeVerifier,
            requestId,
            now.plus(STATE_TTL),
            now);
    repository.save(request);
    return state;
  }

  /** Atomically consumes the state; an unknown, expired or already-used state is rejected. */
  @Transactional
  public SsoAuthRequest consume(String state) {
    if (state == null || state.isBlank()) {
      throw invalidState();
    }
    String hash = sha256(state);
    if (repository.consume(hash, clock.instant()) != 1) {
      throw invalidState();
    }
    return repository.findById(hash).orElseThrow(SsoStateService::invalidState);
  }

  /** Removes expired authorization rows; runs hourly and is safe to call from any replica. */
  @Scheduled(fixedDelay = 3_600_000L)
  @Transactional
  public int purgeExpired() {
    return (int) repository.deleteByExpiresAtBefore(clock.instant().minus(STATE_TTL));
  }

  /** Cryptographically random URL-safe token used for state, nonce and PKCE verifiers. */
  public static String randomToken(int bytes) {
    byte[] buffer = new byte[bytes];
    RANDOM.nextBytes(buffer);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer);
  }

  /** Hex SHA-256 digest used as the storage key for authorization state. */
  public static String sha256(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return java.util.HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is not available", ex);
    }
  }

  private static AwapException invalidState() {
    return new AwapException(
        ErrorCode.SSO_STATE_INVALID,
        HttpStatus.BAD_REQUEST,
        "The SSO sign-in request is invalid or expired.");
  }
}
