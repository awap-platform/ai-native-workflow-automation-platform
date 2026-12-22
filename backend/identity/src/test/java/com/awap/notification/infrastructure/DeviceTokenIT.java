package com.awap.notification.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.application.DeviceTokenProtector;
import com.awap.notification.application.DeviceTokenService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * PostgreSQL migration, unique constraint and per-user cap checks for device tokens (issue 632).
 */
@Testcontainers(disabledWithoutDocker = true)
class DeviceTokenIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static JdbcTemplate admin;

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
  }

  private static void insertToken(UUID tenant, UUID user, String hash) {
    admin.update(
        "INSERT INTO device_tokens (id, tenant_id, user_id, platform, token_hash, token_ciphertext,"
            + " created_at, last_seen_at) VALUES (?, ?, ?, 'ANDROID', ?, 'cipher', ?, ?)",
        UUID.randomUUID(),
        tenant,
        user,
        hash,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
  }

  @Test
  void migrationEnforcesTheUniqueTokenHashAndRlsPolicy() {
    String hash = "a".repeat(64);
    insertToken(TENANT, USER, hash);

    assertThatThrownBy(() -> insertToken(TENANT, USER, hash)).isInstanceOf(RuntimeException.class);

    Integer policies =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE tablename = 'device_tokens'"
                + " AND policyname = 'device_tokens_isolation'",
            Integer.class);
    assertThat(policies).isEqualTo(1);
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity FROM pg_class WHERE relname = 'device_tokens'", Boolean.class);
    assertThat(rls).isTrue();
  }

  @Test
  void serviceEnforcesThePerUserCapAgainstTheStoredActiveCount() {
    DeviceTokenRepository repository = mock(DeviceTokenRepository.class);
    UserRepository users = mock(UserRepository.class);
    User user = mock(User.class);
    when(user.isDeleted()).thenReturn(false);
    when(users.findByIdAndTenantId(USER, TENANT)).thenReturn(Optional.of(user));
    when(repository.findByTenantIdAndTokenHash(any(), any())).thenReturn(Optional.empty());
    when(repository.countByTenantIdAndUserIdAndRevokedAtIsNull(TENANT, USER))
        .thenReturn((long) DeviceTokenService.MAX_ACTIVE_TOKENS_PER_USER);
    DeviceTokenService service =
        new DeviceTokenService(
            repository,
            users,
            new DeviceTokenProtector("device-token-it-key"),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC),
            DeviceTokenService.MAX_ACTIVE_TOKENS_PER_USER);

    assertThatThrownBy(
            () -> service.register(TENANT, USER, "ANDROID", "fcm-token-abcdefghijklmnop123456"))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_CONFLICT);
    assertThat(admin.queryForObject("SELECT count(*) FROM device_tokens", Integer.class))
        .isGreaterThanOrEqualTo(1);
  }
}
