package com.awap.notification.application;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.UserDeletedEvent;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.domain.DevicePlatform;
import com.awap.notification.domain.DeviceToken;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.DeviceTokenRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Registers, refreshes, lists and revokes mobile device tokens for the caller only. */
@Service
public class DeviceTokenService implements PushTokenRevoker {

  public static final String REGISTERED_METRIC = "awap.push.devices.registered";
  public static final String REVOKED_METRIC = "awap.push.tokens.revoked";
  public static final int MAX_ACTIVE_TOKENS_PER_USER = 10;

  private static final Pattern TOKEN_PATTERN = Pattern.compile("^[A-Za-z0-9_.:\\-]{16,4096}$");

  private final DeviceTokenRepository repository;
  private final UserRepository userRepository;
  private final DeviceTokenProtector protector;
  private final MeterRegistry meterRegistry;
  private final Clock clock;
  private final int maxActiveTokens;

  @Autowired
  public DeviceTokenService(
      DeviceTokenRepository repository,
      UserRepository userRepository,
      DeviceTokenProtector protector,
      MeterRegistry meterRegistry,
      @Value("${awap.notification.max-device-tokens:10}") int maxActiveTokens) {
    this(repository, userRepository, protector, meterRegistry, Clock.systemUTC(), maxActiveTokens);
  }

  public DeviceTokenService(
      DeviceTokenRepository repository,
      UserRepository userRepository,
      DeviceTokenProtector protector,
      MeterRegistry meterRegistry,
      Clock clock,
      int maxActiveTokens) {
    this.repository = repository;
    this.userRepository = userRepository;
    this.protector = protector;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
    this.maxActiveTokens = maxActiveTokens;
  }

  @Transactional
  public DeviceTokenView register(UUID tenantId, UUID userId, String platformRaw, String tokenRaw) {
    requireUser(tenantId, userId);
    DevicePlatform platform = DevicePlatform.parse(platformRaw);
    String token = validateToken(tokenRaw);
    String hash = DeviceTokenProtector.hashToken(token);
    Instant now = now();
    Optional<DeviceToken> existing = repository.findByTenantIdAndTokenHash(tenantId, hash);
    if (existing.isPresent()) {
      DeviceToken row = existing.get();
      if (!row.getUserId().equals(userId)) {
        throw AwapException.conflict("Device token is already registered to another user.");
      }
      boolean reactivating = !row.isActive();
      if (reactivating && activeCount(tenantId, userId) >= maxActiveTokens) {
        throw AwapException.conflict("Device token limit reached for this user.");
      }
      row.refresh(platform, protector.protect(token), now);
      return toView(repository.save(row), token);
    }
    if (activeCount(tenantId, userId) >= maxActiveTokens) {
      throw AwapException.conflict("Device token limit reached for this user.");
    }
    DeviceToken saved =
        repository.save(
            new DeviceToken(tenantId, userId, platform, hash, protector.protect(token), now));
    meterRegistry.counter(REGISTERED_METRIC, "platform", platform.name()).increment();
    return toView(saved, token);
  }

  @Transactional
  public DeviceTokenView refresh(UUID tenantId, UUID userId, String platformRaw, String tokenRaw) {
    requireUser(tenantId, userId);
    DevicePlatform platform = DevicePlatform.parse(platformRaw);
    String token = validateToken(tokenRaw);
    DeviceToken row =
        repository
            .findByTenantIdAndTokenHash(tenantId, DeviceTokenProtector.hashToken(token))
            .filter(candidate -> candidate.getUserId().equals(userId))
            .filter(DeviceToken::isActive)
            .orElseThrow(() -> AwapException.notFound("Device token not found."));
    row.refresh(platform, row.getTokenCiphertext(), now());
    return toView(repository.save(row), token);
  }

  @Transactional(readOnly = true)
  public List<DeviceTokenView> list(UUID tenantId, UUID userId) {
    return repository
        .findByTenantIdAndUserIdAndRevokedAtIsNullOrderByLastSeenAtDesc(tenantId, userId)
        .stream()
        .map(row -> toView(row, protector.unprotect(row.getTokenCiphertext())))
        .toList();
  }

  @Transactional
  public void revoke(UUID tenantId, UUID userId, UUID tokenId) {
    DeviceToken row =
        repository
            .findByIdAndTenantIdAndUserId(tokenId, tenantId, userId)
            .orElseThrow(() -> AwapException.notFound("Device token not found."));
    if (row.isActive()) {
      row.revoke(now());
      repository.save(row);
      meterRegistry.counter(REVOKED_METRIC, "reason", "user_revoked").increment();
    }
  }

  @Transactional
  public int revokeAllForUser(UUID tenantId, UUID userId) {
    int revoked = repository.revokeAllForUser(tenantId, userId, now());
    if (revoked > 0) {
      meterRegistry.counter(REVOKED_METRIC, "reason", "user_deleted").increment(revoked);
    }
    return revoked;
  }

  @Transactional(readOnly = true)
  public List<String> activeTokens(UUID tenantId, UUID userId) {
    return repository
        .findByTenantIdAndUserIdAndRevokedAtIsNullOrderByLastSeenAtDesc(tenantId, userId)
        .stream()
        .map(row -> protector.unprotect(row.getTokenCiphertext()))
        .toList();
  }

  @Override
  @Transactional
  public void revokeIfPush(
      UUID tenantId, NotificationChannel channel, String recipient, String reason) {
    if (channel != NotificationChannel.PUSH || recipient == null || recipient.isBlank()) {
      return;
    }
    repository
        .findByTenantIdAndTokenHash(tenantId, DeviceTokenProtector.hashToken(recipient))
        .filter(DeviceToken::isActive)
        .ifPresent(
            row -> {
              row.revoke(now());
              repository.save(row);
              meterRegistry.counter(REVOKED_METRIC, "reason", "provider_rejected").increment();
            });
  }

  @EventListener
  @Transactional
  public void onUserDeleted(UserDeletedEvent event) {
    revokeAllForUser(event.tenantId(), event.userId());
  }

  private void requireUser(UUID tenantId, UUID userId) {
    userRepository
        .findByIdAndTenantId(userId, tenantId)
        .filter(user -> !user.isDeleted())
        .orElseThrow(() -> AwapException.notFound("User not found."));
  }

  private long activeCount(UUID tenantId, UUID userId) {
    return repository.countByTenantIdAndUserIdAndRevokedAtIsNull(tenantId, userId);
  }

  private static String validateToken(String tokenRaw) {
    if (tokenRaw == null || tokenRaw.isBlank()) {
      throw AwapException.validation("Device token is required.");
    }
    String token = tokenRaw.trim();
    if (token.length() < 16) {
      throw AwapException.validation("Device token is too short.");
    }
    if (token.length() > 4096) {
      throw AwapException.validation("Device token is too long.");
    }
    if (!TOKEN_PATTERN.matcher(token).matches()) {
      throw AwapException.validation("Device token contains invalid characters.");
    }
    return token;
  }

  private DeviceTokenView toView(DeviceToken row, String rawToken) {
    String suffix = rawToken.length() <= 4 ? "" : rawToken.substring(rawToken.length() - 4);
    String masked = "***" + suffix;
    return new DeviceTokenView(
        row.getId(),
        row.getPlatform().name(),
        masked,
        row.getCreatedAt(),
        row.getLastSeenAt(),
        row.getRevokedAt());
  }

  private Instant now() {
    return clock.instant();
  }

  /** Masked projection; the raw provider token never leaves the server. */
  public record DeviceTokenView(
      UUID id,
      String platform,
      String tokenMasked,
      Instant createdAt,
      Instant lastSeenAt,
      Instant revokedAt) {}
}
