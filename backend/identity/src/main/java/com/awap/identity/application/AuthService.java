package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.RefreshToken;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshIdempotencyCache;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.AuthAccountRateLimiter;
import com.awap.identity.infrastructure.security.JwtService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Authentication use cases: login, refresh rotation, logout and current user lookup. */
@Service
public class AuthService {

  /** Metric published when a concurrent refresh was answered with the token already issued. */
  public static final String IDEMPOTENT_METRIC = "awap_auth_refresh_idempotent_hits_total";

  private static final Logger LOGGER = LoggerFactory.getLogger(AuthService.class);
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private final TenantRepository tenantRepository;
  private final UserRepository userRepository;
  private final RefreshTokenRepository refreshTokenRepository;
  private final JwtService jwtService;
  private final PasswordEncoder passwordEncoder;
  private final AuthAccountRateLimiter accountRateLimiter;
  private final RefreshTokenRotationService rotationService;
  private final RefreshIdempotencyCache idempotencyCache;
  private final MeterRegistry meterRegistry;

  @org.springframework.beans.factory.annotation.Autowired
  public AuthService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      RefreshTokenRepository refreshTokenRepository,
      JwtService jwtService,
      PasswordEncoder passwordEncoder,
      AuthAccountRateLimiter accountRateLimiter,
      RefreshTokenRotationService rotationService,
      RefreshIdempotencyCache idempotencyCache,
      MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
    this.idempotencyCache = idempotencyCache;
    this.tenantRepository = tenantRepository;
    this.userRepository = userRepository;
    this.refreshTokenRepository = refreshTokenRepository;
    this.jwtService = jwtService;
    this.passwordEncoder = passwordEncoder;
    this.accountRateLimiter = accountRateLimiter;
    this.rotationService = rotationService;
  }

  /** Test convenience: no account rate limiting, caller-supplied access-token revocation. */
  public AuthService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      RefreshTokenRepository refreshTokenRepository,
      JwtService jwtService,
      PasswordEncoder passwordEncoder,
      AccessTokenRevocation accessTokens) {
    this(
        tenantRepository,
        userRepository,
        refreshTokenRepository,
        jwtService,
        passwordEncoder,
        AuthAccountRateLimiter.disabled(),
        new RefreshTokenRotationService(
            refreshTokenRepository,
            accessTokens,
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            java.time.Duration.ofSeconds(10L),
            java.time.Clock.systemUTC()),
        RefreshIdempotencyCache.disabled(),
        new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
  }

  @Transactional(noRollbackFor = AwapException.class)
  public TokenPair login(String tenantSlug, String email, String password) {
    accountRateLimiter.check(tenantSlug, email);
    Tenant tenant =
        tenantRepository.findBySlugRls(tenantSlug).orElseThrow(this::invalidCredentials);
    User user =
        userRepository
            .findByTenantIdAndEmailRls(tenant.getId(), email)
            .orElseThrow(this::invalidCredentials);
    if (user.isLocked()) {
      throw lockedAccount();
    }
    if (!passwordEncoder.matches(password, user.getPasswordHash())) {
      userRepository.recordFailedLogin(user.getId());
      LOGGER.warn("Login failed for tenant '{}' user '{}'", tenantSlug, mask(email));
      throw invalidCredentials();
    }
    userRepository.resetFailedLogin(user.getId());
    // Issue #424: a pending signup must not log in, even with the correct password. The check runs
    // after the password so it cannot be used to probe whether a tenant exists.
    // Issue #652: a tenant pending deletion is refused from the request on; the check runs after
    // the password so it cannot be used to probe whether a tenant exists.
    if (tenant.isPendingDeletion() || tenant.isDeleted()) {
      throw new AwapException(
          ErrorCode.TENANT_DELETION_PENDING,
          HttpStatus.FORBIDDEN,
          "This tenant is pending deletion and cannot sign in.");
    }
    if (tenant.isPendingVerification()) {
      throw new AwapException(
          ErrorCode.TENANT_NOT_VERIFIED,
          HttpStatus.FORBIDDEN,
          "Verify the admin e-mail address before signing in.");
    }
    upgradePasswordHashIfNeeded(user, password);
    IssuedTokens issued = issueTokens(user, UUID.randomUUID());
    refreshTokenRepository.save(issued.entity());
    return issued.pair();
  }

  /**
   * Rotates a refresh token inside its family (issue #423).
   *
   * <p>A token that was already rotated is either a concurrent refresh from another tab (inside the
   * grace window, absorbed) or a replay of a stolen token (outside it, the whole family is
   * revoked).
   */
  @Transactional
  public TokenPair refresh(String rawRefreshToken) {
    RefreshToken stored =
        refreshTokenRepository
            .findByTokenHashRls(hashToken(rawRefreshToken))
            .orElseThrow(this::invalidRefreshToken);
    if (stored.isRevoked()) {
      return handleRotatedToken(stored);
    }
    if (stored.isExpired(Instant.now())) {
      throw invalidRefreshToken();
    }
    User user = userRepository.findById(stored.getUserId()).orElseThrow(this::invalidRefreshToken);
    IssuedTokens issued = issueTokens(user, stored.getFamilyId());
    if (!refreshTokenRepository.claimRotation(
        stored.getId(), issued.entity().getId(), Instant.now())) {
      // Lost the race between the read and the claim: decide on the freshly loaded row.
      return handleRotatedToken(
          refreshTokenRepository.findByTokenHashRls(stored.getTokenHash()).orElse(stored));
    }
    refreshTokenRepository.save(issued.entity());
    // Issue 532: a second refresh inside the grace window answers with this exact token.
    idempotencyCache.remember(stored.getFamilyId(), issued.pair().refreshToken());
    return issued.pair();
  }

  /**
   * Issues a token pair for a user authenticated through a trusted SSO flow. The access token and
   * the refresh-token row are created together, exactly like a password login, so revocation and
   * rotation work identically for federated sessions.
   */
  @Transactional
  public TokenPair issueSsoSession(User user) {
    IssuedTokens issued = issueTokens(user, UUID.randomUUID());
    refreshTokenRepository.save(issued.entity());
    return issued.pair();
  }

  @Transactional
  public void logout(String rawRefreshToken) {
    if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
      return;
    }
    refreshTokenRepository
        .findByTokenHashRls(hashToken(rawRefreshToken))
        .ifPresent(token -> rotationService.revokeFamilyOnLogout(token.getFamilyId()));
  }

  /**
   * Handles a token that has already been rotated: absorb a concurrent refresh, or revoke the
   * family when the presentation looks like a replay.
   */
  private TokenPair handleRotatedToken(RefreshToken stored) {
    if (!rotationService.isGraceReissue(stored)) {
      rotationService.revokeFamilyAfterReuse(stored);
      throw invalidRefreshToken();
    }
    User user = userRepository.findById(stored.getUserId()).orElseThrow(this::invalidRefreshToken);
    // Issue 532: inside the window the same answer is returned, so a client that fans out two
    // refresh calls does not have to reconcile two tokens. The access token is minted per call (a
    // shared jti would make revocation of one response revoke both), the refresh token is not.
    Optional<String> cached = idempotencyCache.recall(stored.getFamilyId());
    if (cached.isPresent()) {
      JwtService.IssuedAccessToken accessToken =
          jwtService.issueAccessToken(
              user.getId(), user.getTenantId(), user.getEmail(), user.getRole());
      Counter.builder(IDEMPOTENT_METRIC)
          .description("Concurrent refreshes answered with the refresh token already issued")
          .tag("tenant", stored.getTenantId() == null ? "unknown" : stored.getTenantId().toString())
          .register(meterRegistry)
          .increment();
      rotationService.recordGraceReissue(stored);
      return new TokenPair(
          accessToken.token(), cached.get(), jwtService.accessTokenTtl().toSeconds());
    }
    IssuedTokens issued = issueTokens(user, stored.getFamilyId());
    rotationService.rotateWithinFamily(stored, issued.entity());
    rotationService.recordGraceReissue(stored);
    idempotencyCache.remember(stored.getFamilyId(), issued.pair().refreshToken());
    return issued.pair();
  }

  @Transactional(readOnly = true)
  public User me(UUID userId) {
    return userRepository
        .findById(userId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, "User not found."));
  }

  /**
   * Re-encodes a legacy hash once, on a successful login (issue #422).
   *
   * <p>A bare BCrypt hash from before the migration is reported as upgradable, so the first login
   * writes an Argon2id hash and every later login is a plain comparison. The clear-text password is
   * only used for the encode call; nothing about it is logged.
   */
  private void upgradePasswordHashIfNeeded(User user, String password) {
    if (!passwordEncoder.upgradeEncoding(user.getPasswordHash())) {
      return;
    }
    userRepository.updatePasswordHash(user.getId(), passwordEncoder.encode(password));
    LOGGER.info(
        "Upgraded the password hash for tenant '{}' user '{}'",
        user.getTenantId(),
        mask(user.getEmail()));
  }

  /**
   * Builds a token pair inside {@code familyId}; the caller persists the entity so a rotation can
   * claim the old row first (issue #423).
   */
  private IssuedTokens issueTokens(User user, UUID familyId) {
    JwtService.IssuedAccessToken accessToken =
        jwtService.issueAccessToken(
            user.getId(), user.getTenantId(), user.getEmail(), user.getRole());
    String refreshToken = generateOpaqueToken();
    RefreshToken entity =
        RefreshToken.issued(
            user.getTenantId(),
            user.getId(),
            hashToken(refreshToken),
            Instant.now().plus(jwtService.refreshTokenTtl()),
            familyId,
            accessToken.jti(),
            accessToken.expiresAt());
    TokenPair pair =
        new TokenPair(accessToken.token(), refreshToken, jwtService.accessTokenTtl().toSeconds());
    return new IssuedTokens(pair, entity);
  }

  /** A freshly built token pair together with the refresh-token row that backs it. */
  private record IssuedTokens(TokenPair pair, RefreshToken entity) {}

  private String generateOpaqueToken() {
    byte[] bytes = new byte[32];
    SECURE_RANDOM.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private String hashToken(String token) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
      return Base64.getUrlEncoder().withoutPadding().encodeToString(hash);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is not available", ex);
    }
  }

  private AwapException invalidCredentials() {
    return new AwapException(
        ErrorCode.INVALID_CREDENTIALS, HttpStatus.UNAUTHORIZED, "Invalid credentials.");
  }

  private String mask(String email) {
    int at = email.indexOf('@');
    if (at <= 0) {
      return "***";
    }
    return email.charAt(0) + "***" + email.substring(at);
  }

  private AwapException invalidRefreshToken() {
    return new AwapException(
        ErrorCode.REFRESH_TOKEN_INVALID,
        HttpStatus.UNAUTHORIZED,
        "Refresh token is invalid or expired.");
  }

  private AwapException lockedAccount() {
    return new AwapException(
        ErrorCode.ACCOUNT_LOCKED, HttpStatus.LOCKED, "Account is temporarily locked.");
  }
}
