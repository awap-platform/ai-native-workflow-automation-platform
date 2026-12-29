package com.awap.dr.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.dr.application.ErasureWindowService;
import com.awap.dr.application.RestoreWindowCheck;
import com.awap.dr.application.RestoreWindowCheck.Reason;
import com.awap.dr.domain.ErasureWindow;
import java.sql.Timestamp;
import java.time.Instant;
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
 * PostgreSQL integration proof for the erasure window evidence and override audit (issue 655):
 * append-only audit, completed erasure watermark, tenant deletion watermark, prior request metadata
 * guard, audited override with re-erasure follow-up, UTC-only input and failure branches.
 */
@Testcontainers(disabledWithoutDocker = true)
class ErasureWindowIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant ERASED_AT = Instant.parse("2026-12-20T10:00:00Z");
  private static final UUID ACTOR = UUID.randomUUID();

  private static JdbcTemplate admin;
  private static ErasureWindowRepository windows;
  private static RestoreOverrideRepository overrides;
  private static ErasureWindowService service;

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
    windows = new ErasureWindowRepository(admin);
    overrides = new RestoreOverrideRepository(admin);
    service = new ErasureWindowService(windows, overrides);
  }

  private static UUID tenant() {
    return UUID.randomUUID();
  }

  private static void evidence(UUID tenant, Instant erasedAt) {
    admin.update(
        "INSERT INTO erasure_evidence (id, request_id, tenant_id, subject_reference, erased_at,"
            + " actor_id, table_counts, total_rows) VALUES (?, ?, ?, ?, ?, ?, '{}'::jsonb, 0)",
        UUID.randomUUID(),
        UUID.randomUUID(),
        tenant,
        "ref-" + UUID.randomUUID(),
        Timestamp.from(erasedAt),
        ACTOR);
  }

  private static void deletionEvidence(UUID tenant, Instant deletedAt) {
    admin.update(
        "INSERT INTO tenant_deletion_evidence (id, request_id, tenant_id, deleted_at, actor_id,"
            + " table_counts, object_counts, total_rows, total_objects)"
            + " VALUES (?, ?, ?, ?, ?, '{}'::jsonb, '{}'::jsonb, 0, 0)",
        UUID.randomUUID(),
        UUID.randomUUID(),
        tenant,
        Timestamp.from(deletedAt),
        ACTOR);
  }

  private static void priorErasureRequest(UUID tenant) {
    admin.update(
        "INSERT INTO data_subject_requests (id, tenant_id, subject_id, request_type, status,"
            + " requested_by, requested_at) VALUES (?, ?, ?, 'ERASURE', 'REQUESTED', ?, ?)",
        UUID.randomUUID(),
        tenant,
        UUID.randomUUID(),
        ACTOR,
        Timestamp.from(ERASED_AT));
  }

  private static String iso(Instant instant) {
    return instant.toString();
  }

  @Test
  void migrationAddsTheAppendOnlyOverrideAuditAndFollowUpTables() {
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM information_schema.tables"
                    + " WHERE table_name IN ('restore_override_audit', 're_erasure_followups')",
                Integer.class))
        .isEqualTo(2);
    UUID tenant = tenant();
    UUID followUpId =
        overrides.recordOverride(
            tenant, ERASED_AT.minusSeconds(60), ERASED_AT, ACTOR, "quarterly drill override");
    assertThat(overrides.findAudits(tenant)).hasSize(1);
    UUID auditId = overrides.findAudits(tenant).get(0).id();
    assertThat(overrides.findFollowUp(followUpId))
        .get()
        .satisfies(
            followUp -> {
              assertThat(followUp.overrideId()).isEqualTo(auditId);
              assertThat(followUp.status()).isEqualTo("PENDING");
              assertThat(followUp.completedAt()).isNull();
            });
    assertThatThrownBy(
            () ->
                admin.update(
                    "UPDATE restore_override_audit SET reason = 'rewritten' WHERE id = ?", auditId))
        .hasMessageContaining("append-only");
    assertThatThrownBy(
            () -> admin.update("DELETE FROM restore_override_audit WHERE id = ?", auditId))
        .hasMessageContaining("append-only");
  }

  @Test
  void storesErasureEvidenceAndReturnsTheMinimumRestorePoint() {
    UUID tenant = tenant();
    assertThat(windows.latestErasureAt(tenant)).isEmpty();
    assertThat(service.minimumRestorePoint(tenant, "SYSTEM_ADMIN").minimumRestorePoint()).isNull();
    evidence(tenant, ERASED_AT);
    evidence(tenant, ERASED_AT.plusSeconds(3600));
    deletionEvidence(tenant, ERASED_AT.plusSeconds(7200));

    assertThat(windows.latestErasureAt(tenant)).contains(ERASED_AT.plusSeconds(7200));
    ErasureWindow window = service.minimumRestorePoint(tenant, "SYSTEM_ADMIN");
    assertThat(window.tenantId()).isEqualTo(tenant);
    assertThat(window.minimumRestorePoint()).isEqualTo(ERASED_AT.plusSeconds(7200));
    assertThatThrownBy(() -> service.minimumRestorePoint(tenant, "TENANT_ADMIN"))
        .hasMessageContaining("Only system administrators");
    assertThatThrownBy(() -> service.minimumRestorePoint(null, "SYSTEM_ADMIN"))
        .hasMessageContaining("required");
  }

  @Test
  void allowsAfterEvidenceRefusesBeforeAndRejectsNonUtcInput() {
    UUID tenant = tenant();
    priorErasureRequest(tenant);
    assertThat(windows.hasPriorErasureRequests(tenant)).isTrue();
    RestoreWindowCheck.Decision missing = service.check(tenant, iso(ERASED_AT), false, null, null);
    assertThat(missing.allowed()).isFalse();
    assertThat(missing.reason()).isEqualTo(Reason.REFUSED_MISSING_METADATA);

    evidence(tenant, ERASED_AT);
    assertThat(service.check(tenant, iso(ERASED_AT.plusSeconds(1)), false, null, null).allowed())
        .isTrue();
    RestoreWindowCheck.Decision early =
        service.check(tenant, iso(ERASED_AT.minusSeconds(1)), false, null, null);
    assertThat(early.allowed()).isFalse();
    assertThat(early.reason()).isEqualTo(Reason.REFUSED_BEFORE_ERASURE);
    assertThatThrownBy(() -> service.check(tenant, "2026-12-20T10:00:00+03:00", false, null, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTC");
    assertThat(RestoreWindowCheck.parseUtcTimestamp(iso(ERASED_AT))).isEqualTo(ERASED_AT);
    assertThatThrownBy(() -> service.check(null, iso(ERASED_AT), false, null, null))
        .hasMessageContaining("required");
  }

  @Test
  void overrideRecordsAuditCreatesFollowUpAndCanBeCompleted() {
    UUID tenant = tenant();
    evidence(tenant, ERASED_AT);

    RestoreWindowCheck.Decision decision =
        service.check(
            tenant, iso(ERASED_AT.minusSeconds(3600)), true, ACTOR, "DR emergency override");

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reason()).isEqualTo(Reason.OVERRIDE_AUDITED);
    assertThat(decision.overrideUsed()).isTrue();
    assertThat(decision.followUpId()).isNotNull();
    assertThat(overrides.findAudits(tenant))
        .singleElement()
        .satisfies(
            audit -> {
              assertThat(audit.actorId()).isEqualTo(ACTOR);
              assertThat(audit.reason()).isEqualTo("DR emergency override");
              assertThat(audit.restoreTimestamp()).isEqualTo(ERASED_AT.minusSeconds(3600));
              assertThat(audit.latestErasureAt()).isEqualTo(ERASED_AT);
            });
    assertThat(overrides.findFollowUp(decision.followUpId()))
        .get()
        .satisfies(followUp -> assertThat(followUp.status()).isEqualTo("PENDING"));

    overrides.markFollowUpCompleted(decision.followUpId(), ERASED_AT.plusSeconds(600));
    assertThat(overrides.findFollowUp(decision.followUpId()))
        .get()
        .satisfies(
            followUp -> {
              assertThat(followUp.status()).isEqualTo("COMPLETED");
              assertThat(followUp.completedAt()).isEqualTo(ERASED_AT.plusSeconds(600));
            });
  }
}
