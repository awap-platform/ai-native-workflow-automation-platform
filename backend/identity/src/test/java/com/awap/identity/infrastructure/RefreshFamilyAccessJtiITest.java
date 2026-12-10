package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
 * Real PostgreSQL proof for the access-token side of a refresh-token family (issue 523): the lookup
 * only returns tokens that still have lifetime left, it keeps working after the family was revoked,
 * and it answers on the unauthenticated path where no tenant setting exists (RLS).
 */
@Testcontainers(disabledWithoutDocker = true)
class RefreshFamilyAccessJtiITest {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-09-01T10:00:00Z");

  private static JdbcTemplate admin;
  private static JdbcTemplate app;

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
    app =
        new JdbcTemplate(
            new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "awap_app", "awap_app"));
  }

  @Test
  void everyFamilyTokenThatRemembersAnAccessTokenIsReturned() {
    Fixture fixture = fixture();
    UUID live = UUID.randomUUID();
    UUID revokedRefreshTokenWithLiveAccessToken = UUID.randomUUID();
    UUID expired = UUID.randomUUID();
    insert(fixture, live, NOW.plusSeconds(600), false);
    insert(fixture, revokedRefreshTokenWithLiveAccessToken, NOW.plusSeconds(120), true);
    insert(fixture, expired, NOW.minusSeconds(1), false);
    // A legacy row without an access token must not appear.
    insert(fixture, null, null, false);

    List<Map<String, Object>> rows = familyAccessTokens(fixture.familyId());

    assertThat(rows)
        .extracting(row -> row.get("access_jti"))
        .containsExactlyInAnyOrder(live, revokedRefreshTokenWithLiveAccessToken, expired);
  }

  @Test
  void theLookupStillAnswersAfterTheFamilyWasRevoked() {
    Fixture fixture = fixture();
    UUID live = UUID.randomUUID();
    insert(fixture, live, NOW.plusSeconds(300), false);

    // The reuse path revokes first and only then needs to know what to denylist.
    admin.queryForObject(
        "SELECT awap_revoke_refresh_family(?, true)", Integer.class, fixture.familyId());

    assertThat(familyAccessTokens(fixture.familyId()))
        .extracting(row -> row.get("access_jti"))
        .containsExactly(live);
  }

  @Test
  void anotherFamilyNeverSeesTheTokens() {
    Fixture fixture = fixture();
    Fixture other = fixture();
    UUID mine = UUID.randomUUID();
    insert(fixture, mine, NOW.plusSeconds(300), false);
    insert(other, UUID.randomUUID(), NOW.plusSeconds(300), false);

    assertThat(familyAccessTokens(fixture.familyId()))
        .extracting(row -> row.get("access_jti"))
        .containsExactly(mine);
  }

  private static List<Map<String, Object>> familyAccessTokens(UUID familyId) {
    // Runs as awap_app with no awap.tenant_id set: the SECURITY DEFINER function must answer.
    return app.queryForList(
        "SELECT access_jti, access_expires_at FROM awap_find_refresh_family_access_tokens(?)",
        familyId);
  }

  private static void insert(
      Fixture fixture, UUID accessJti, Instant accessExpiresAt, boolean revokedRefreshToken) {
    admin.update(
        "INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at, revoked,"
            + " family_id, reuse_detected, access_jti, access_expires_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, false, ?, ?)",
        UUID.randomUUID(),
        fixture.tenantId(),
        fixture.userId(),
        UUID.randomUUID().toString(),
        Timestamp.from(NOW.plusSeconds(604_800)),
        revokedRefreshToken,
        fixture.familyId(),
        accessJti,
        accessExpiresAt == null ? null : Timestamp.from(accessExpiresAt));
  }

  private static Fixture fixture() {
    UUID tenantId = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenants (id, slug, name, plan, max_users, max_workflows,"
            + " max_ai_calls_per_month, active, created_at, updated_at, deleted)"
            + " VALUES (?, ?, ?, 'FREE', 10, 5, 100, true, now(), now(), false)",
        tenantId,
        "t-" + tenantId.toString().substring(0, 8),
        "Tenant " + tenantId);
    UUID userId = UUID.randomUUID();
    admin.update(
        "INSERT INTO users (id, tenant_id, email, password_hash, full_name, role, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, 'hash', 'User', 'TENANT_ADMIN', now(),"
            + " now(), false)",
        userId,
        tenantId,
        userId + "@example.com");
    return new Fixture(tenantId, userId, UUID.randomUUID());
  }

  private record Fixture(UUID tenantId, UUID userId, UUID familyId) {}
}
