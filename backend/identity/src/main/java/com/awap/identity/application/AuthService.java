package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.RefreshToken;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.RefreshTokenRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.AuthAccountRateLimiter;
import com.awap.identity.infrastructure.security.JwtService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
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

  private static final Logger LOGGER = LoggerFactory.getLogger(AuthService.class);
  private static final SecureRandom SECURE_RANDOM = new SecureRandom();

  private final TenantRepository tenantRepository;
  private final UserRepository userRepository;
  private final RefreshTokenRepository refreshTokenRepository;
  private final JwtService jwtService;
  private final PasswordEncoder passwordEncoder;
  private final AuthAccountRateLimiter accountRateLimiter;

  @org.springframework.beans.factory.annotation.Autowired
  public AuthService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      RefreshTokenRepository refreshTokenRepository,
      JwtService jwtService,
      PasswordEncoder passwordEncoder,
      AuthAccountRateLimiter accountRateLimiter) {
    this.tenantRepository = tenantRepository;
    this.userRepository = userRepository;
    this.refreshTokenRepository = refreshTokenRepository;
    this.jwtService = jwtService;
    this.passwordEncoder = passwordEncoder;
    this.accountRateLimiter = accountRateLimiter;
  }

  public AuthService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      RefreshTokenRepository refreshTokenRepository,
      JwtService jwtService,
      PasswordEncoder passwordEncoder) {
    this(
        tenantRepository,
        userRepository,
        refreshTokenRepository,
        jwtService,
        passwordEncoder,
        AuthAccountRateLimiter.disabled());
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
    upgradePasswordHashIfNeeded(user, password);
    return issueTokens(user);
  }

  @Transactional
  public TokenPair refresh(String rawRefreshToken) {
    String tokenHash = hashToken(rawRefreshToken);
    RefreshToken stored =
        refreshTokenRepository
            .findByTokenHashRls(tokenHash)
            .filter(token -> !token.isRevoked())
            .filter(token -> token.getExpiresAt().isAfter(Instant.now()))
            .orElseThrow(this::invalidRefreshToken);
    refreshTokenRepository.revokeByTokenHash(tokenHash);
    User user = userRepository.findById(stored.getUserId()).orElseThrow(this::invalidRefreshToken);
    return issueTokens(user);
  }

  @Transactional
  public void logout(String rawRefreshToken) {
    if (rawRefreshToken == null || rawRefreshToken.isBlank()) {
      return;
    }
    refreshTokenRepository.revokeByTokenHash(hashToken(rawRefreshToken));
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

  private TokenPair issueTokens(User user) {
    String accessToken =
        jwtService.generateAccessToken(
            user.getId(), user.getTenantId(), user.getEmail(), user.getRole());
    String refreshToken = generateOpaqueToken();
    RefreshToken entity =
        new RefreshToken(
            user.getTenantId(),
            user.getId(),
            hashToken(refreshToken),
            Instant.now().plus(jwtService.refreshTokenTtl()));
    refreshTokenRepository.save(entity);
    return new TokenPair(accessToken, refreshToken, jwtService.accessTokenTtl().toSeconds());
  }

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
