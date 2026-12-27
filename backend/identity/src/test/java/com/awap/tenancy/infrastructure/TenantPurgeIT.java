package com.awap.tenancy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.identity.domain.TenantDeletionState;
import com.awap.tenancy.application.TenantDeletionService;
import com.awap.tenancy.application.TenantDeletionService.DeletionRequestCreated;
import com.awap.tenancy.application.TenantObjectStore;
import com.awap.tenancy.application.TenantPurgeOutcome;
import com.awap.tenancy.application.TenantPurgeWorker;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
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

/**
 * PostgreSQL integration proof for tenant-level hard deletion (issue 652): the V83 migration, the
 * purge of every tenant table in dependency order (including the append-only incident timeline
 * through the supervised definer function), the retained append-only erasure evidence, the
 * anonymised tenant record, the untouched second tenant, the cooling-off refusal, the confirmation
 * token and resuming a failed purge without counting a row twice.
 */
@Testcontainers(disabledWithoutDocker = true)
class TenantPurgeIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
  private static final UUID ADMIN = UUID.randomUUID();

  private static JdbcTemplate admin;
  private static TenantDeletionRepository requests;
  private static TenantPurgeStepRepository steps;
  private static TenantPurgeRepository purge;
  private static TenantDeletionEvidenceRepository evidence;
  private static MutableClock clock;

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
    ObjectMapper mapper = new ObjectMapper();
    requests = new TenantDeletionRepository(admin);
    steps = new TenantPurgeStepRepository(admin, mapper);
    purge = new TenantPurgeRepository(admin);
    evidence = new TenantDeletionEvidenceRepository(admin, mapper);
    clock = new MutableClock(NOW);
  }

  @Test
  void migrationAddsTheTenantLifecycleColumnsAndTheBookkeepingTables() {
    for (String column :
        List.of(
            "deletion_state", "deletion_requested_at", "deletion_execute_after", "deleted_at")) {
      assertThat(
              admin.queryForObject(
                  "SELECT count(*) FROM information_schema.columns"
                      + " WHERE table_name = 'tenants' AND column_name = ?",
                  Integer.class,
                  column))
          .as(column)
          .isEqualTo(1);
    }
    UUID tenant = createTenant("lifecycle");
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.ACTIVE);
    assertThrownBy(
        () -> admin.update("UPDATE tenants SET deletion_state = 'BOGUS' WHERE id = ?", tenant));
  }

  @Test
  void purgesOneTenantAndLeavesAnOtherTenantUntouched() {
    UUID tenant = createTenant("purged");
    UUID other = createTenant("kept");
    for (UUID id : List.of(tenant, other)) {
      UUID user = user(id, "user." + id + "@example.test");
      refreshToken(id, user);
      comment(id, user, "note " + id);
      delivery(id, "key-" + id, user);
      audit(id, user);
      incident(id, user);
      fileRecord(id, user);
      erasureEvidence(id);
    }

    assertThat(purge.tenantTables()).doesNotContain("tenants", "erasure_evidence");
    assertThat(purge.tenantTables()).contains("users", "task_comments", "incident_events");
    assertThat(purge.tenantTables().indexOf("incident_events"))
        .isLessThan(purge.tenantTables().indexOf("incidents"));

    TenantObjectStore objectStore = mock(TenantObjectStore.class);
    when(objectStore.deleteTenantObjects(tenant)).thenReturn(4);
    when(objectStore.deleteTenantObjects(
            org.mockito.ArgumentMatchers.argThat(id -> !tenant.equals(id))))
        .thenReturn(0);
    TenantPurgeWorker worker = worker(objectStore);
    TenantDeletionService service =
        new TenantDeletionService(requests, evidence, worker, clock, 24);

    assertThatThrownBy(() -> service.requestDeletion("TENANT_ADMIN", ADMIN, tenant))
        .hasMessageContaining("platform administrator");

    DeletionRequestCreated created = service.requestDeletion("SYSTEM_ADMIN", ADMIN, tenant);

    assertThat(created.request().status()).isEqualTo(TenantDeletionStatus.PENDING);
    assertThat(created.confirmationToken()).isNotBlank();
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.PENDING_DELETION);
    assertThat(
            admin.queryForObject("SELECT active FROM tenants WHERE id = ?", Boolean.class, tenant))
        .isFalse();
    assertThat(service.status("SYSTEM_ADMIN", tenant).request().executeAfter())
        .isEqualTo(NOW.plus(Duration.ofHours(24)));

    // The cooling-off window and the confirmation token are enforced before anything is deleted.
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", tenant, "wrong-token"))
        .hasMessageContaining("does not match");
    assertThatThrownBy(
            () -> service.confirmDeletion("SYSTEM_ADMIN", tenant, created.confirmationToken()))
        .hasMessageContaining("cooling-off");
    assertThat(count("users", tenant)).isEqualTo(1);

    clock.set(NOW.plus(Duration.ofHours(25)));
    TenantPurgeOutcome outcome =
        service.confirmDeletion("SYSTEM_ADMIN", tenant, created.confirmationToken());

    assertThat(outcome.request().status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    TenantDeletionEvidence row = outcome.evidence();
    assertThat(row).isNotNull();
    assertThat(row.actorId()).isEqualTo(ADMIN);
    assertThat(row.totalObjects()).isEqualTo(4);
    assertThat(row.objectCounts()).containsEntry("versions", 4);
    assertThat(row.tableCounts())
        .containsEntry("SESSIONS_REVOKED", 1)
        .containsEntry("OBJECT_STORE_PURGED", 4)
        .containsEntry("TENANT_ANONYMISED", 1);
    assertThat(row.tableCounts().get("TABLE:users")).isEqualTo(1);
    assertThat(row.tableCounts().get("TABLE:incident_events")).isEqualTo(1);

    for (String table :
        List.of(
            "users",
            "refresh_tokens",
            "task_comments",
            "notification_deliveries",
            "organization_audit_events",
            "incidents",
            "incident_events",
            "file_records",
            "erasure_evidence",
            "data_subject_requests")) {
      if ("erasure_evidence".equals(table)) {
        continue;
      }
      assertThat(count(table, tenant)).as(table).isZero();
      assertThat(count(table, other)).as(table).isEqualTo(1);
    }
    assertThat(count("data_subject_request_steps", tenant)).isZero();
    assertThat(count("data_subject_request_steps", other)).isZero();
    // The append-only erasure evidence is retained, and still refuses updates and deletes.
    assertThat(count("erasure_evidence", tenant)).isEqualTo(1);
    assertThatThrownBy(
            () -> admin.update("DELETE FROM erasure_evidence WHERE tenant_id = ?", tenant))
        .hasMessageContaining("append-only");

    // The tenant row is kept as an anonymised minimum record.
    assertThat(
            admin.queryForMap(
                "SELECT deletion_state, slug, name, active, deleted, deletion_requested_at,"
                    + " deleted_at FROM tenants WHERE id = ?",
                tenant))
        .containsEntry("deletion_state", "DELETED")
        .containsEntry("slug", "deleted-" + tenant)
        .containsEntry("name", "Deleted tenant")
        .containsEntry("active", false)
        .containsEntry("deleted", true);
    assertThat(
            admin.queryForObject("SELECT count(*) FROM tenants WHERE id = ?", Integer.class, other))
        .isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT deletion_state FROM tenants WHERE id = ?", String.class, other))
        .isEqualTo("ACTIVE");

    // The evidence row is append-only and matches the recorded steps.
    assertThat(countRequests(tenant)).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM tenant_purge_steps WHERE tenant_id = ?",
                Integer.class,
                tenant))
        .isEqualTo(3 + purge.tenantTables().size());
    assertThatThrownBy(
            () ->
                admin.update(
                    "UPDATE tenant_deletion_evidence SET total_rows = 1 WHERE tenant_id = ?",
                    tenant))
        .hasMessageContaining("append-only");
    assertThatThrownBy(
            () -> admin.update("DELETE FROM tenant_deletion_evidence WHERE tenant_id = ?", tenant))
        .hasMessageContaining("append-only");

    // Confirming a completed request returns the stored evidence and deletes nothing else.
    TenantPurgeOutcome replay =
        service.confirmDeletion("SYSTEM_ADMIN", tenant, created.confirmationToken());
    assertThat(replay.evidence().id()).isEqualTo(row.id());
    assertThat(count("users", other)).isEqualTo(1);
  }

  @Test
  void resumesAFailedPurgeWithoutDeletingOrCountingAStepTwice() {
    UUID tenant = createTenant("resume");
    UUID user = user(tenant, "resume@example.test");
    refreshToken(tenant, user);
    comment(tenant, user, "resume comment");

    TenantObjectStore broken = mock(TenantObjectStore.class);
    when(broken.deleteTenantObjects(tenant)).thenThrow(new IllegalStateException("minio down"));
    TenantDeletionService service =
        new TenantDeletionService(requests, evidence, worker(broken), clock, 1);
    DeletionRequestCreated created = service.requestDeletion("SYSTEM_ADMIN", ADMIN, tenant);
    clock.set(clock.instant().plus(Duration.ofHours(2)));

    TenantPurgeOutcome failed =
        service.confirmDeletion("SYSTEM_ADMIN", tenant, created.confirmationToken());

    assertThat(failed.request().status()).isEqualTo(TenantDeletionStatus.FAILED);
    assertThat(failed.request().failureReason()).isEqualTo("OBJECT_STORE_PURGED: minio down");
    assertThat(failed.evidence()).isNull();
    assertThat(count("users", tenant)).isZero();
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.PENDING_DELETION);
    int stepsAfterFailure = count("tenant_purge_steps", tenant);

    TenantObjectStore working = mock(TenantObjectStore.class);
    when(working.deleteTenantObjects(tenant)).thenReturn(3);
    TenantPurgeWorker resumedWorker = worker(working);
    TenantPurgeOutcome resumed = resumedWorker.purge(created.request().id());

    assertThat(resumed.request().status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    assertThat(resumed.evidence().totalObjects()).isEqualTo(3);
    assertThat(resumed.evidence().tableCounts())
        .containsEntry("SESSIONS_REVOKED", 1)
        .containsEntry("TABLE:users", 1)
        .containsEntry("TABLE:task_comments", 1)
        .containsEntry("OBJECT_STORE_PURGED", 3)
        .containsEntry("TENANT_ANONYMISED", 1);
    // SESSIONS_REVOKED, task_comments, users, refresh_tokens, objects, the tenant row.
    assertThat(resumed.evidence().totalRows()).isEqualTo(1 + 1 + 1 + 1 + 3 + 1);
    assertThat(resumed.evidence().tableCounts()).containsEntry("TABLE:refresh_tokens", 1);
    assertThat(count("tenant_purge_steps", tenant)).isEqualTo(stepsAfterFailure + 2);
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.DELETED);
    assertThat(evidence.findByRequestId(created.request().id())).isPresent();
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM tenant_deletion_evidence WHERE tenant_id = ?",
                Integer.class,
                tenant))
        .isEqualTo(1);

    TenantPurgeOutcome third = resumedWorker.purge(created.request().id());
    assertThat(third.request().status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    assertThat(count("tenant_purge_steps", tenant)).isEqualTo(stepsAfterFailure + 2);
  }

  @Test
  void theGuardedFunctionsRefuseAnActiveTenantAndTheRetainedTables() {
    UUID active = createTenant("active");
    assertThatThrownBy(() -> purge.purgeTable(active, "users"))
        .hasMessageContaining("not pending deletion");
    assertThat(purge.anonymiseTenant(active)).isZero();
    assertThat(requests.findState(active)).contains(TenantDeletionState.ACTIVE);

    UUID pending = createTenant("pending");
    assertThat(requests.markTenantPendingDeletion(pending, NOW, NOW.plusSeconds(1))).isEqualTo(1);
    assertThatThrownBy(() -> purge.purgeTable(pending, "tenants; DROP TABLE users"))
        .hasMessageContaining("no tenant_id column");
    assertThatThrownBy(() -> purge.purgeTable(pending, "tenants"))
        .hasMessageContaining("no tenant_id column");
    assertThat(purge.purgeTable(pending, "users")).isZero();
    assertThat(purge.anonymiseTenant(pending)).isEqualTo(1);
    assertThat(requests.findState(pending)).contains(TenantDeletionState.DELETED);
  }

  private static TenantPurgeWorker worker(TenantObjectStore store) {
    return new TenantPurgeWorker(
        requests, steps, purge, evidence, store, new SimpleMeterRegistry(), clock);
  }

  private static int count(String table, UUID tenant) {
    Integer total =
        admin.queryForObject(
            "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, tenant);
    return total == null ? 0 : total;
  }

  private static int countRequests(UUID tenant) {
    Integer total =
        admin.queryForObject(
            "SELECT count(*) FROM tenant_deletion_requests WHERE tenant_id = ?",
            Integer.class,
            tenant);
    return total == null ? 0 : total;
  }

  private static void assertThrownBy(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertThatThrownBy(call).isInstanceOf(RuntimeException.class);
  }

  private static UUID createTenant(String slug) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenants (id, slug, name, plan, max_users, max_workflows,"
            + " max_ai_calls_per_month, active, created_at, updated_at, deleted)"
            + " VALUES (?, ?, 'Tenant', 'FREE', 10, 10, 1000, true, ?, ?, false)",
        id,
        slug + "-" + id.toString().substring(0, 8),
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    return id;
  }

  private static UUID user(UUID tenant, String email) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO users (id, tenant_id, email, password_hash, full_name, role, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, 'hash', 'User', 'EMPLOYEE', ?, ?, false)",
        id,
        tenant,
        email,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    return id;
  }

  private static void refreshToken(UUID tenant, UUID userId) {
    admin.update(
        "INSERT INTO refresh_tokens (id, tenant_id, user_id, token_hash, expires_at, revoked)"
            + " VALUES (?, ?, ?, ?, ?, false)",
        UUID.randomUUID(),
        tenant,
        userId,
        "hash-" + UUID.randomUUID(),
        Timestamp.from(NOW.plusSeconds(86_400)));
  }

  private static void comment(UUID tenant, UUID author, String body) {
    admin.update(
        "INSERT INTO task_comments (id, tenant_id, task_id, author_id, body, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, ?, ?, ?, ?, false)",
        UUID.randomUUID(),
        tenant,
        UUID.randomUUID(),
        author,
        body,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
  }

  private static void delivery(UUID tenant, String dedupeKey, UUID userId) {
    admin.update(
        "INSERT INTO notification_deliveries (id, tenant_id, dedupe_key, channel, recipient,"
            + " template_key, status, attempts, created_at, updated_at, dedupe_expires_at)"
            + " VALUES (?, ?, ?, 'EMAIL', ?, 'task-assigned', 'SENT', 1, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        dedupeKey,
        userId + "@example.test",
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        Timestamp.from(NOW.plusSeconds(3_600)));
  }

  private static void audit(UUID tenant, UUID actor) {
    admin.update(
        "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id, action,"
            + " actor_id, created_at) VALUES (?, ?, 'USER', ?, 'USER_CREATED', ?, ?)",
        UUID.randomUUID(),
        tenant,
        actor,
        actor,
        Timestamp.from(NOW));
  }

  private static void incident(UUID tenant, UUID actor) {
    UUID incident = UUID.randomUUID();
    admin.update(
        "INSERT INTO incidents (id, tenant_id, title, severity, default_severity,"
            + " impact_criteria, status, opened_at, response_due_at, resolution_due_at, created_by,"
            + " created_at, updated_at) VALUES (?, ?, 'Outage', 'SEV2', 'SEV2', 'Customers cannot"
            + " sign in', 'OPEN', ?, ?, ?, ?, ?, ?)",
        incident,
        tenant,
        Timestamp.from(NOW),
        Timestamp.from(NOW.plusSeconds(600)),
        Timestamp.from(NOW.plusSeconds(3600)),
        actor,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    admin.update(
        "INSERT INTO incident_events (id, tenant_id, incident_id, event_type, actor_id, occurred_at)"
            + " VALUES (?, ?, ?, 'OPENED', ?, ?)",
        UUID.randomUUID(),
        tenant,
        incident,
        actor,
        Timestamp.from(NOW));
  }

  private static void fileRecord(UUID tenant, UUID createdBy) {
    UUID id = UUID.randomUUID();
    admin.update(
        "INSERT INTO file_records (id, tenant_id, name, content_type, size, bucket, object_key,"
            + " status, created_at, created_by) VALUES (?, ?, 'note.txt', 'text/plain', 5,"
            + " 'awap-files', ?, 'PROMOTED', ?, ?)",
        id,
        tenant,
        tenant + "/" + id + "/note.txt",
        Timestamp.from(NOW),
        createdBy);
  }

  private static void erasureEvidence(UUID tenant) {
    UUID request = UUID.randomUUID();
    admin.update(
        "INSERT INTO data_subject_requests (id, tenant_id, subject_id, request_type, status,"
            + " requested_by, requested_at) VALUES (?, ?, ?, 'ERASURE', 'REQUESTED', ?, ?)",
        request,
        tenant,
        UUID.randomUUID(),
        ADMIN,
        Timestamp.from(NOW));
    admin.update(
        "INSERT INTO erasure_evidence (id, request_id, tenant_id, subject_reference, erased_at,"
            + " actor_id, table_counts, total_rows)"
            + " VALUES (?, ?, ?, 'ref', ?, ?, '{}'::jsonb, 0)",
        UUID.randomUUID(),
        request,
        tenant,
        Timestamp.from(NOW),
        ADMIN);
  }

  private static final class MutableClock extends Clock {

    private Instant instant;

    private MutableClock(Instant instant) {
      this.instant = instant;
    }

    void set(Instant next) {
      this.instant = next;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
