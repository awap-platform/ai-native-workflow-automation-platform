package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.awap.notification.application.NotificationPreferenceService.PreferenceEntry;
import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.NotificationPreferenceRepository;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL RLS, unique key and cache invalidation checks for notification preferences (633). */
@Testcontainers(disabledWithoutDocker = true)
class NotificationPreferenceIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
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

  @Test
  void persistsPreferencesUnderRlsAndUniqueKey() {
    UUID tenant = UUID.randomUUID();
    admin.update(
        "INSERT INTO notification_preferences"
            + " (id, tenant_id, user_id, event_category, channel, enabled, updated_at)"
            + " VALUES (?, ?, NULL, 'TASK', 'SMS', TRUE, ?)",
        UUID.randomUUID(),
        tenant,
        Timestamp.from(NOW));
    assertThatThrownBy(
            () ->
                admin.update(
                    "INSERT INTO notification_preferences"
                        + " (id, tenant_id, user_id, event_category, channel, enabled, updated_at)"
                        + " VALUES (?, ?, NULL, 'TASK', 'SMS', FALSE, ?)",
                    UUID.randomUUID(),
                    tenant,
                    Timestamp.from(NOW)))
        .isInstanceOf(RuntimeException.class);
    Integer policies =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE tablename = 'notification_preferences'"
                + " AND policyname = 'notification_preferences_isolation'",
            Integer.class);
    assertThat(policies).isEqualTo(1);
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity FROM pg_class WHERE relname = 'notification_preferences'",
            Boolean.class);
    assertThat(rls).isTrue();
    Integer otherRows =
        admin.queryForObject(
            "SELECT count(*) FROM notification_preferences WHERE tenant_id = ?",
            Integer.class,
            UUID.randomUUID());
    assertThat(otherRows).isZero();
  }

  @Test
  void invalidatesTheCachedPreferenceAfterAnUpdate() {
    NotificationPreferenceRepository repository = new NotificationPreferenceRepository(admin);
    OrganizationAuditEventRepository audit = mock(OrganizationAuditEventRepository.class);
    NotificationPreferenceService service =
        new NotificationPreferenceService(
            repository, audit, new SimpleMeterRegistry(), Clock.fixed(NOW, ZoneOffset.UTC));

    assertThat(service.overrides(TENANT)).isEmpty();
    service.update(TENANT, ACTOR, List.of(new PreferenceEntry("TASK", "SMS", true)));

    assertThat(service.overrides(TENANT))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.category()).isEqualTo(NotificationCategory.TASK);
              assertThat(row.channel()).isEqualTo(NotificationChannel.SMS);
              assertThat(row.enabled()).isTrue();
            });
    assertThat(service.enabledChannels(TENANT, NotificationCategory.TASK))
        .contains(NotificationChannel.SMS);
    verify(audit, times(1)).save(any());
  }
}
