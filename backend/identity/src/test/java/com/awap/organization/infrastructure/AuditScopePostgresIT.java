package com.awap.organization.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Proves the audit-scope model against a real PostgreSQL 16 with row-level security (issue #534).
 *
 * <p>Every visibility assertion runs as the non-owner runtime role {@code awap_app} (created by
 * V12), exactly like the application, and the admin path issues {@code SET LOCAL ROLE awap_admin}
 * inside a transaction the way {@code AdminScopeSession} does. The chain is applied twice — up to
 * V68, then to the latest — so the backfill is exercised on rows that really existed before it.
 *
 * <p>The methods are ordered: the destructive retention test runs last and asserts relative counts,
 * so no test depends on another one's leftovers except where the order says so on purpose.
 */
@Testcontainers(disabledWithoutDocker = true)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuditScopePostgresIT {

  private static final UUID TENANT_A = UUID.randomUUID();
  private static final UUID TENANT_B = UUID.randomUUID();
  private static final String PLATFORM = "00000000-0000-0000-0000-000000000000";

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static JdbcTemplate owner;

  @BeforeAll
  static void migrateWithLegacyRows() {
    flyway("68").migrate();
    owner =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    for (int index = 0; index < 500; index++) {
      insertLegacyRow(TENANT_A, "TENANT_SIGNUP_REQUESTED");
      insertLegacyRow(UUID.fromString(PLATFORM), "TENANT_SIGNUP_REJECTED");
    }
    flyway("latest").migrate();
  }

  private static Flyway flyway(String target) {
    var configuration =
        Flyway.configure()
            .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
            .locations("classpath:db/migration");
    return ("68".equals(target)
            ? configuration.target(MigrationVersion.fromVersion("68"))
            : configuration)
        .load();
  }

  private static void insertLegacyRow(UUID tenant, String action) {
    owner.update(
        "insert into organization_audit_events"
            + " (id, tenant_id, entity_type, entity_id, action, new_value, created_at)"
            + " values (?, ?, 'TENANT', ?, ?, 'reason=duplicate_slug', now())",
        UUID.randomUUID(),
        tenant,
        tenant,
        action);
  }

  private static Connection appConnection() throws SQLException {
    Connection connection =
        DriverManager.getConnection(POSTGRES.getJdbcUrl(), "awap_app", "awap_app");
    // SET LOCAL only takes effect inside a transaction block, so every session runs in one.
    connection.setAutoCommit(false);
    return connection;
  }

  private static void execute(Connection connection, String sql) throws SQLException {
    try (Statement statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  private static long count(Connection connection, boolean admin, UUID tenant, String where)
      throws SQLException {
    if (admin) {
      execute(connection, "set local role awap_admin");
    }
    if (tenant != null) {
      execute(connection, "select set_config('awap.tenant_id', '" + tenant + "', true)");
    }
    try (Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery(
                "select count(*) from organization_audit_events where " + where)) {
      rows.next();
      return rows.getLong(1);
    }
  }

  private static Long scalar(String sql, Object... args) {
    return owner.queryForObject(sql, Long.class, args);
  }

  @Test
  @Order(1)
  void theBackfillScopesEveryLegacyRowAndLeavesNoNull() {
    assertThat(scalar("select count(*) from organization_audit_events where scope is null"))
        .isZero();
    assertThat(scalar("select count(*) from organization_audit_events where scope = 'PLATFORM'"))
        .isEqualTo(500);
    assertThat(scalar("select count(*) from organization_audit_events where scope = 'TENANT'"))
        .isEqualTo(500);
  }

  @Test
  @Order(2)
  void theBackfillIsIdempotent() {
    assertThat(
            owner.update("update organization_audit_events set scope = scope where scope is null"))
        .isZero();
  }

  @Test
  @Order(3)
  void aTenantSessionSeesNeitherPlatformRowsNorAnotherTenant() throws Exception {
    try (Connection connection = appConnection()) {
      assertThat(count(connection, false, TENANT_A, "scope = 'PLATFORM'")).isZero();
      assertThat(count(connection, false, TENANT_A, "tenant_id = '" + TENANT_B + "'")).isZero();
      assertThat(count(connection, false, TENANT_A, "true")).isEqualTo(500);
      connection.rollback();
    }
  }

  @Test
  @Order(4)
  void theAdminRoleSeesPlatformRowsWithoutATenantContext() throws Exception {
    try (Connection connection = appConnection()) {
      assertThat(count(connection, true, null, "scope = 'PLATFORM'")).isEqualTo(500);
      assertThat(count(connection, true, null, "scope = 'TENANT'")).isZero();
      connection.rollback();
    }
  }

  @Test
  @Order(5)
  void theAdminRoleAddsTheBoundTenantButNeverAnotherOne() throws Exception {
    try (Connection connection = appConnection()) {
      assertThat(count(connection, true, TENANT_A, "true")).isEqualTo(1000);
      assertThat(count(connection, true, TENANT_A, "tenant_id = '" + TENANT_B + "'")).isZero();
      connection.rollback();
    }
  }

  @Test
  @Order(6)
  void theAdminRoleCannotInsert() throws Exception {
    try (Connection connection = appConnection()) {
      execute(connection, "set local role awap_admin");
      assertThatThrownBy(
              () ->
                  execute(
                      connection,
                      "insert into organization_audit_events"
                          + " (id, scope, tenant_id, entity_type, entity_id, action, created_at)"
                          + " values (gen_random_uuid(), 'PLATFORM', '"
                          + PLATFORM
                          + "', 'TENANT', '"
                          + PLATFORM
                          + "', 'X', now())"))
          .isInstanceOf(SQLException.class)
          .hasMessageContaining("permission denied");
      connection.rollback();
    }
  }

  @Test
  @Order(7)
  void scopeAndTenantCanNeverDisagree() {
    assertThatThrownBy(
            () ->
                owner.update(
                    "insert into organization_audit_events"
                        + " (id, scope, tenant_id, entity_type, entity_id, action, created_at)"
                        + " values (gen_random_uuid(), 'PLATFORM', ?, 'TENANT', ?, 'X', now())",
                    TENANT_A,
                    TENANT_A))
        .hasMessageContaining("organization_audit_scope_tenant_check");
    assertThatThrownBy(
            () ->
                owner.update(
                    "insert into organization_audit_events"
                        + " (id, scope, tenant_id, entity_type, entity_id, action, created_at)"
                        + " values (gen_random_uuid(), 'TENANT', ?, 'TENANT', ?, 'X', now())",
                    UUID.fromString(PLATFORM),
                    UUID.fromString(PLATFORM)))
        .hasMessageContaining("organization_audit_scope_tenant_check");
    assertThatThrownBy(
            () ->
                owner.update(
                    "insert into organization_audit_events"
                        + " (id, scope, tenant_id, entity_type, entity_id, action, created_at)"
                        + " values (gen_random_uuid(), 'SYSTEM', ?, 'TENANT', ?, 'X', now())",
                    TENANT_A,
                    TENANT_A))
        .hasMessageContaining("organization_audit_scope_check");
  }

  @Test
  @Order(8)
  void theAdminRoleExistsAndIsNotALoginRole() {
    assertThat(
            owner.queryForObject(
                "select rolcanlogin from pg_roles where rolname = 'awap_admin'", Boolean.class))
        .isFalse();
    assertThat(
            scalar(
                "select count(*) from pg_auth_members m"
                    + " join pg_roles r on r.oid = m.member"
                    + " join pg_roles g on g.oid = m.roleid"
                    + " where r.rolname = 'awap_app' and g.rolname = 'awap_admin'"))
        .isEqualTo(1);
  }

  @Test
  @Order(9)
  void theCompatibilityViewKeepsTheCallersPolicies() throws Exception {
    try (Connection connection = appConnection()) {
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("select count(*) from platform_audit_events")) {
        rows.next();
        assertThat(rows.getLong(1)).isZero();
      }
      connection.rollback();
    }
    try (Connection connection = appConnection()) {
      execute(connection, "set local role awap_admin");
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("select count(*) from platform_audit_events")) {
        rows.next();
        assertThat(rows.getLong(1)).isPositive();
      }
      connection.rollback();
    }
  }

  @Test
  @Order(10)
  void theWriterFunctionScopesAccordingToTheTenantArgument() {
    long platformBefore =
        scalar("select count(*) from organization_audit_events where scope = 'PLATFORM'");

    owner.execute(
        "select awap_record_tenant_signup_audit(null, 'TENANT_SIGNUP_REJECTED', 'reason=x', null)");
    owner.execute(
        "select awap_record_tenant_signup_audit('"
            + TENANT_A
            + "', 'TENANT_SIGNUP_REQUESTED', 'slug=s', null)");

    assertThat(
            scalar(
                "select count(*) from organization_audit_events where scope = 'PLATFORM'"
                    + " and action = 'TENANT_SIGNUP_REJECTED' and new_value = 'reason=x'"))
        .isEqualTo(1);
    assertThat(scalar("select count(*) from organization_audit_events where scope = 'PLATFORM'"))
        .isEqualTo(platformBefore + 1);
    assertThat(
            scalar(
                "select count(*) from organization_audit_events where scope = 'TENANT'"
                    + " and tenant_id = ?",
                TENANT_A))
        .isEqualTo(501);
  }

  @Test
  @Order(11)
  void theAdminRoleIsTransactionLocal() throws Exception {
    try (Connection connection = appConnection()) {
      execute(connection, "set local role awap_admin");
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("select current_user")) {
        rows.next();
        assertThat(rows.getString(1)).isEqualTo("awap_admin");
      }
      connection.commit();
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("select current_user")) {
        rows.next();
        assertThat(rows.getString(1)).isEqualTo("awap_app");
      }
      try (Statement statement = connection.createStatement();
          ResultSet rows =
              statement.executeQuery("select count(*) from organization_audit_events")) {
        rows.next();
        assertThat(rows.getLong(1)).isZero();
      }
      connection.rollback();
    }
  }

  @Test
  @Order(12)
  void retentionDeletesOnlyPlatformRowsOlderThanTheCutoff() {
    UUID oldPlatform = UUID.randomUUID();
    UUID boundaryPlatform = UUID.randomUUID();
    UUID oldTenant = UUID.randomUUID();
    OffsetDateTime cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusDays(401);
    OffsetDateTime older = cutoff.minusDays(1);
    long platformBefore =
        scalar("select count(*) from organization_audit_events where scope = 'PLATFORM'");
    long tenantBefore =
        scalar("select count(*) from organization_audit_events where scope = 'TENANT'");

    insertAuditRow(oldPlatform, "PLATFORM", UUID.fromString(PLATFORM), "OLD_PLATFORM", older);
    insertAuditRow(boundaryPlatform, "PLATFORM", UUID.fromString(PLATFORM), "BOUNDARY", cutoff);
    insertAuditRow(oldTenant, "TENANT", TENANT_A, "OLD_TENANT", older);

    Integer purged =
        owner.queryForObject("select awap_purge_platform_audit(?)", Integer.class, cutoff);

    assertThat(purged).isEqualTo(1);
    assertThat(scalar("select count(*) from organization_audit_events where scope = 'PLATFORM'"))
        .isEqualTo(platformBefore + 1);
    assertThat(scalar("select count(*) from organization_audit_events where id = ?", oldPlatform))
        .isZero();
    assertThat(
            scalar("select count(*) from organization_audit_events where id = ?", boundaryPlatform))
        .isEqualTo(1);
    assertThat(scalar("select count(*) from organization_audit_events where scope = 'TENANT'"))
        .isEqualTo(tenantBefore + 1);
    assertThat(scalar("select count(*) from organization_audit_events where id = ?", oldTenant))
        .isEqualTo(1);
  }

  private static void insertAuditRow(
      UUID id, String scope, UUID tenant, String action, OffsetDateTime createdAt) {
    owner.update(
        "insert into organization_audit_events"
            + " (id, scope, tenant_id, entity_type, entity_id, action, created_at)"
            + " values (?, ?, ?, 'TENANT', ?, ?, ?)",
        id,
        scope,
        tenant,
        tenant,
        action,
        createdAt);
  }
}
