package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.User;
import com.awap.identity.domain.UserDeletedEvent;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.application.DeviceTokenService.DeviceTokenView;
import com.awap.notification.domain.DevicePlatform;
import com.awap.notification.domain.DeviceToken;
import com.awap.notification.infrastructure.DeviceTokenRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DeviceTokenServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String TOKEN = "fcm-token-abcdefghijklmnop123456";

  private final DeviceTokenRepository repository = mock(DeviceTokenRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final DeviceTokenProtector protector = new DeviceTokenProtector("unit-test-key");
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final DeviceTokenService service =
      new DeviceTokenService(
          repository, users, protector, registry, Clock.fixed(NOW, ZoneOffset.UTC), 2);

  @BeforeEach
  void setUp() {
    User user = mock(User.class);
    when(user.isDeleted()).thenReturn(false);
    when(users.findByIdAndTenantId(USER, TENANT)).thenReturn(Optional.of(user));
    when(repository.save(any(DeviceToken.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
  }

  @Test
  void registersAValidTokenForTheCallerAndReturnsAMaskedProjection() {
    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.empty());
    when(repository.countByTenantIdAndUserIdAndRevokedAtIsNull(TENANT, USER)).thenReturn(0L);

    DeviceTokenView view = service.register(TENANT, USER, "android", TOKEN);

    assertThat(view.tokenMasked()).isEqualTo("***3456");
    assertThat(view.tokenMasked()).doesNotContain(TOKEN);
    assertThat(view.platform()).isEqualTo("ANDROID");
    ArgumentCaptor<DeviceToken> stored = ArgumentCaptor.forClass(DeviceToken.class);
    verify(repository).save(stored.capture());
    assertThat(stored.getValue().getTokenCiphertext()).doesNotContain(TOKEN);
    assertThat(protector.unprotect(stored.getValue().getTokenCiphertext())).isEqualTo(TOKEN);
    assertThat(stored.getValue().getTokenHash()).hasSize(64);
    assertThat(registry.get(DeviceTokenService.REGISTERED_METRIC).counter().count()).isEqualTo(1);
  }

  @Test
  void updatesLastSeenAtOnRefreshWithoutDuplicatingTheRow() {
    DeviceToken existing =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW.minusSeconds(60));
    when(repository.findByTenantIdAndTokenHash(TENANT, DeviceTokenProtector.hashToken(TOKEN)))
        .thenReturn(Optional.of(existing));

    DeviceTokenView view = service.refresh(TENANT, USER, "IOS", TOKEN);

    assertThat(view.lastSeenAt()).isEqualTo(NOW);
    assertThat(view.createdAt()).isEqualTo(NOW.minusSeconds(60));
    verify(repository).save(existing);
    assertThat(existing.getCreatedAt()).isEqualTo(NOW.minusSeconds(60));
  }

  @Test
  void rejectsBlankShortOversizedAndInvalidCharacterTokens() {
    for (String invalid :
        List.of("", "   ", "short", "a".repeat(4097), "has spaces in token value!")) {
      assertThatThrownBy(() -> service.register(TENANT, USER, "ANDROID", invalid))
          .isInstanceOf(AwapException.class)
          .extracting(ex -> ((AwapException) ex).errorCode())
          .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
    verify(repository, never()).save(any());
  }

  @Test
  void rejectsUnknownPlatformAndForeignTenantRelation() {
    assertThatThrownBy(() -> service.register(TENANT, USER, "WINDOWS", TOKEN))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("platform");
    assertThatThrownBy(() -> service.register(TENANT, USER, null, TOKEN))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("platform is required");
    assertThatThrownBy(() -> service.register(TENANT, USER, "  ", TOKEN))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("platform is required");
    when(users.findByIdAndTenantId(USER, TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.register(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void refusesRegistrationBeyondThePerUserCap() {
    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.empty());
    when(repository.countByTenantIdAndUserIdAndRevokedAtIsNull(TENANT, USER)).thenReturn(2L);

    assertThatThrownBy(() -> service.register(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_CONFLICT);
    verify(repository, never()).save(any());
  }

  @Test
  void rejectsDuplicateRegistrationByAnotherUserAndIsIdempotentForTheSameUser() {
    DeviceToken other =
        new DeviceToken(
            TENANT,
            UUID.randomUUID(),
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW.minusSeconds(30));
    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.of(other));
    assertThatThrownBy(() -> service.register(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("another user");

    DeviceToken own =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW.minusSeconds(30));
    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.of(own));
    DeviceTokenView view = service.register(TENANT, USER, "ANDROID", TOKEN);
    assertThat(view.lastSeenAt()).isEqualTo(NOW);
    verify(repository).save(own);
  }

  @Test
  void revokesAllTokensWhenTheUserIsDeleted() {
    when(repository.revokeAllForUser(TENANT, USER, NOW)).thenReturn(3);

    service.onUserDeleted(new UserDeletedEvent(TENANT, USER));

    verify(repository).revokeAllForUser(TENANT, USER, NOW);
    assertThat(
            registry
                .get(DeviceTokenService.REVOKED_METRIC)
                .tag("reason", "user_deleted")
                .counter()
                .count())
        .isEqualTo(3);
  }

  @Test
  void revokesOnlyTheCallersTokenAndUsesNotFoundForForeignIds() {
    UUID tokenId = UUID.randomUUID();
    DeviceToken row =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.IOS,
            "a".repeat(64),
            protector.protect(TOKEN),
            NOW.minusSeconds(10));
    when(repository.findByIdAndTenantIdAndUserId(tokenId, TENANT, USER))
        .thenReturn(Optional.of(row));
    service.revoke(TENANT, USER, tokenId);
    assertThat(row.isActive()).isFalse();
    verify(repository).save(row);

    UUID foreign = UUID.randomUUID();
    when(repository.findByIdAndTenantIdAndUserId(foreign, TENANT, USER))
        .thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.revoke(TENANT, USER, foreign))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void returnsActiveRawTokensForPushResolutionAndRejectsUnknownRefresh() {
    DeviceToken row =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW);
    when(repository.findByTenantIdAndUserIdAndRevokedAtIsNullOrderByLastSeenAtDesc(TENANT, USER))
        .thenReturn(List.of(row));
    assertThat(service.activeTokens(TENANT, USER)).containsExactly(TOKEN);

    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.refresh(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);

    row.revoke(NOW);
    when(repository.findByTenantIdAndTokenHash(TENANT, DeviceTokenProtector.hashToken(TOKEN)))
        .thenReturn(Optional.of(row));
    assertThatThrownBy(() -> service.refresh(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void revokesATokenWhenPushPermanentlyRejectedAndIgnoresOtherChannels() {
    DeviceToken row =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW);
    when(repository.findByTenantIdAndTokenHash(TENANT, DeviceTokenProtector.hashToken(TOKEN)))
        .thenReturn(Optional.of(row));

    service.revokeIfPush(
        TENANT, com.awap.notification.domain.NotificationChannel.EMAIL, TOKEN, "x");
    assertThat(row.isActive()).isTrue();
    service.revokeIfPush(TENANT, com.awap.notification.domain.NotificationChannel.PUSH, null, "x");
    assertThat(row.isActive()).isTrue();
    service.revokeIfPush(
        TENANT, com.awap.notification.domain.NotificationChannel.PUSH, TOKEN, "FCM_REJECTED");

    assertThat(row.isActive()).isFalse();
    assertThat(
            registry
                .get(DeviceTokenService.REVOKED_METRIC)
                .tag("reason", "provider_rejected")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void reactivatesARevokedTokenRespectingTheCap() {
    String hash = DeviceTokenProtector.hashToken(TOKEN);
    DeviceToken revoked =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            hash,
            protector.protect(TOKEN),
            NOW.minusSeconds(60));
    revoked.revoke(NOW.minusSeconds(30));
    when(repository.findByTenantIdAndTokenHash(TENANT, hash)).thenReturn(Optional.of(revoked));
    when(repository.countByTenantIdAndUserIdAndRevokedAtIsNull(TENANT, USER)).thenReturn(2L);
    assertThatThrownBy(() -> service.register(TENANT, USER, "ANDROID", TOKEN))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_CONFLICT);

    when(repository.countByTenantIdAndUserIdAndRevokedAtIsNull(TENANT, USER)).thenReturn(1L);
    DeviceTokenView view = service.register(TENANT, USER, "WEB", TOKEN);
    assertThat(view.revokedAt()).isNull();
    assertThat(view.platform()).isEqualTo("WEB");
  }

  @Test
  void reportsEncryptionAndDigestFailuresDefensively() throws Exception {
    assertThatThrownBy(() -> protector.unprotect("not-valid-ciphertext"))
        .hasMessageContaining("could not be decrypted");
    java.lang.reflect.Field keyField = DeviceTokenProtector.class.getDeclaredField("key");
    keyField.setAccessible(true);
    Object original = keyField.get(protector);
    try {
      keyField.set(protector, new javax.crypto.spec.SecretKeySpec(new byte[5], "AES"));
      assertThatThrownBy(() -> protector.protect("token"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("encryption is unavailable");
    } finally {
      keyField.set(protector, original);
    }
    try (org.mockito.MockedStatic<java.security.MessageDigest> mocked =
        org.mockito.Mockito.mockStatic(java.security.MessageDigest.class)) {
      mocked
          .when(() -> java.security.MessageDigest.getInstance("SHA-256"))
          .thenThrow(new java.security.NoSuchAlgorithmException("missing"));
      assertThatThrownBy(() -> DeviceTokenProtector.hashToken("token"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("SHA-256 is not available");
    }
  }

  @Test
  void knowsWhenTheProtectorReceivesACorruptedValue() {
    assertThatThrownBy(() -> protector.unprotect("not-valid-ciphertext"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("could not be decrypted");
  }

  @Test
  void listsOnlyActiveTokensAndMasksEachProjection() {
    DeviceToken row =
        new DeviceToken(
            TENANT,
            USER,
            DevicePlatform.ANDROID,
            DeviceTokenProtector.hashToken(TOKEN),
            protector.protect(TOKEN),
            NOW);
    when(repository.findByTenantIdAndUserIdAndRevokedAtIsNullOrderByLastSeenAtDesc(TENANT, USER))
        .thenReturn(List.of(row));
    List<DeviceTokenView> view = service.list(TENANT, USER);
    assertThat(view)
        .singleElement()
        .satisfies(v -> assertThat(v.tokenMasked()).isEqualTo("***3456"));
  }
}
