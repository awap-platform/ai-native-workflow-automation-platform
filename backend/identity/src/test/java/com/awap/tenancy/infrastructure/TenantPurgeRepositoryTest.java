package com.awap.tenancy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.identity.domain.TenantDeletionState;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * Repository-level proof of the V83 schema statements (issue 652), kept in the unit suite so the
 * quality gate measures the SQL of the four tenant deletion repositories; the end-to-end purge flow
 * lives in TenantPurgeIT.
 */
@Testcontainers(disabledWithoutDocker = true)
class TenantPurgeRepositoryTest {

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
  }

  @Test
  void storesTheRequestLifecycleFromPendingToCompleted() {
    UUID tenant = createTenant("lifecycle");
    UUID other = createTenant("lifecycle-other");
    int openAtStart = requests.countOpenRequests();
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.ACTIVE);
    assertThat(requests.findState(UUID.randomUUID())).isEmpty();

    Instant executeAfter = NOW.plusSeconds(86_400);
    assertThat(requests.markTenantPendingDeletion(tenant, NOW, executeAfter)).isEqualTo(1);
    assertThat(requests.markTenantPendingDeletion(tenant, NOW, executeAfter)).isZero();
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.PENDING_DELETION);
    Map<String, Object> row =
        admin.queryForMap(
            "SELECT active, deletion_requested_at, deletion_execute_after FROM tenants WHERE id = ?",
            tenant);
    assertThat(row.get("active")).isEqualTo(false);
    assertThat(((Timestamp) row.get("deletion_requested_at")).toInstant()).isEqualTo(NOW);

    UUID id = UUID.randomUUID();
    TenantDeletionRequest request =
        new TenantDeletionRequest(
            id, tenant, ADMIN, NOW, executeAfter, TenantDeletionStatus.PENDING, null, null);
    requests.insertRequest(request, "digest-abc", executeAfter);
    assertThat(requests.findRequest(id)).contains(request);
    assertThat(requests.findLatestRequest(tenant)).contains(request);
    assertThat(requests.findTokenDigest(id)).contains("digest-abc");
    assertThat(requests.findRequest(UUID.randomUUID())).isEmpty();
    assertThat(requests.findTokenDigest(UUID.randomUUID())).isEmpty();
    assertThat(requests.findReady(NOW.plusSeconds(1))).isEmpty();
    assertThat(requests.countOpenRequests()).isEqualTo(openAtStart + 1);

    requests.markReady(id);
    assertThat(requests.findReady(NOW)).isEmpty();
    assertThat(requests.findReady(executeAfter)).extracting(TenantDeletionRequest::id).contains(id);
    assertThat(requests.findReady(NOW)).isEmpty();
    requests.markReady(id);
    assertThat(requests.findRequest(id).orElseThrow().status())
        .isEqualTo(TenantDeletionStatus.READY);

    requests.markStatus(id, TenantDeletionStatus.FAILED, "TABLE:users: boom", null);
    TenantDeletionRequest failed = requests.findRequest(id).orElseThrow();
    assertThat(failed.status()).isEqualTo(TenantDeletionStatus.FAILED);
    assertThat(failed.failureReason()).isEqualTo("TABLE:users: boom");
    assertThat(failed.completedAt()).isNull();

    requests.markStatus(id, TenantDeletionStatus.COMPLETED, null, NOW.plusSeconds(30));
    TenantDeletionRequest completed = requests.findRequest(id).orElseThrow();
    assertThat(completed.status()).isEqualTo(TenantDeletionStatus.COMPLETED);
    assertThat(completed.completedAt()).isEqualTo(NOW.plusSeconds(30));
    assertThat(completed.failureReason()).isNull();
    assertThat(requests.countOpenRequests()).isEqualTo(openAtStart);
    assertThat(requests.findLatestRequest(other)).isEmpty();
  }

  @Test
  void recordsStepsWithAndWithoutDetail() {
    UUID tenant = createTenant("steps");
    UUID requestId = requests(tenant);
    assertThat(steps.completedSteps(requestId)).isEmpty();
    assertThat(steps.detail(requestId, "OBJECT_STORE_PURGED")).isEmpty();

    steps.record(requestId, tenant, "SESSIONS_REVOKED", 2, Map.of(), NOW);
    Map<String, Integer> objectDetail = new LinkedHashMap<>();
    objectDetail.put("versions", 7);
    steps.record(requestId, tenant, "OBJECT_STORE_PURGED", 7, objectDetail, NOW.plusSeconds(1));
    steps.record(requestId, tenant, "TENANT_ANONYMISED", 1, null, NOW.plusSeconds(2));

    assertThat(steps.completedSteps(requestId))
        .containsEntry("SESSIONS_REVOKED", 2)
        .containsEntry("OBJECT_STORE_PURGED", 7)
        .containsEntry("TENANT_ANONYMISED", 1);
    assertThat(steps.detail(requestId, "OBJECT_STORE_PURGED")).contains(objectDetail);
    assertThat(steps.detail(requestId, "SESSIONS_REVOKED")).isEmpty();
  }

  @Test
  void roundTripsTheEvidenceCounts() {
    UUID tenant = createTenant("evidence");
    UUID requestId = requests(tenant);
    Map<String, Integer> counts = new LinkedHashMap<>();
    counts.put("SESSIONS_REVOKED", 3);
    counts.put("TABLE:users", 4);
    Map<String, Integer> objects = new LinkedHashMap<>();
    objects.put("versions", 5);
    TenantDeletionEvidence evidenceRow =
        new TenantDeletionEvidence(
            UUID.randomUUID(), requestId, tenant, NOW, ADMIN, counts, objects, 7, 5);

    assertThat(evidence.findByRequestId(requestId)).isEmpty();
    evidence.insert(evidenceRow);

    TenantDeletionEvidence stored = evidence.findByRequestId(requestId).orElseThrow();
    assertThat(stored.id()).isEqualTo(evidenceRow.id());
    assertThat(stored.tenantId()).isEqualTo(tenant);
    assertThat(stored.deletedAt()).isEqualTo(NOW);
    assertThat(stored.actorId()).isEqualTo(ADMIN);
    assertThat(stored.tableCounts()).isEqualTo(counts);
    assertThat(stored.objectCounts()).isEqualTo(objects);
    assertThat(stored.totalRows()).isEqualTo(7);
    assertThat(stored.totalObjects()).isEqualTo(5);
    assertThat(evidence.findByRequestId(UUID.randomUUID())).isEmpty();
  }

  @Test
  void rejectsEvidenceCountsThatAreNotAJsonObject() {
    UUID tenant = createTenant("bad-evidence");
    UUID requestId = UUID.randomUUID();
    admin.update(
        "INSERT INTO tenant_deletion_evidence (id, request_id, tenant_id, deleted_at, actor_id,"
            + " table_counts, object_counts, total_rows, total_objects)"
            + " VALUES (?, ?, ?, ?, ?, '[]'::jsonb, '{}'::jsonb, 0, 0)",
        UUID.randomUUID(),
        requestId,
        tenant,
        Timestamp.from(NOW),
        ADMIN);

    assertThatThrownBy(() -> evidence.findByRequestId(requestId))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("could not read the deletion evidence counts");
  }

  @Test
  void fallsBackToAlphabeticalOrderWhenTheForeignKeysFormACycle() {
    admin.execute("CREATE TABLE cycle_a (id UUID PRIMARY KEY, tenant_id UUID, b_id UUID)");
    admin.execute("CREATE TABLE cycle_b (id UUID PRIMARY KEY, tenant_id UUID, a_id UUID)");
    admin.execute(
        "ALTER TABLE cycle_a ADD CONSTRAINT fk_cycle_a FOREIGN KEY (b_id) REFERENCES cycle_b (id)");
    admin.execute(
        "ALTER TABLE cycle_b ADD CONSTRAINT fk_cycle_b FOREIGN KEY (a_id) REFERENCES cycle_a (id)");
    try {
      List<String> tables = purge.tenantTables();
      assertThat(tables).contains("cycle_a", "cycle_b");
      assertThat(tables.indexOf("cycle_a")).isLessThan(tables.indexOf("cycle_b"));
    } finally {
      admin.execute("DROP TABLE cycle_b CASCADE");
      admin.execute("DROP TABLE cycle_a CASCADE");
    }
  }

  @Test
  void ordersTheTenantTablesAndPurgesThemOnlyAfterTheTenantIsPending() {
    List<String> tables = purge.tenantTables();
    assertThat(tables).isNotEmpty();
    assertThat(tables)
        .doesNotContain(
            "tenants",
            "tenant_deletion_requests",
            "tenant_purge_steps",
            "tenant_deletion_evidence",
            "erasure_evidence");
    assertThat(tables.indexOf("refresh_tokens")).isLessThan(tables.indexOf("users"));
    assertThat(tables.indexOf("incident_events")).isLessThan(tables.indexOf("incidents"));

    UUID tenant = createTenant("purge");
    UUID other = createTenant("purge-other");
    UUID user = user(tenant, "purge@example.test");
    UUID otherUser = user(other, "other@example.test");
    refreshToken(tenant, user);
    refreshToken(other, otherUser);
    revokeAll(other);

    assertThat(purge.revokeSessions(tenant)).isEqualTo(1);
    assertThat(purge.revokeSessions(tenant)).isZero();
    assertThat(
            admin.queryForObject(
                "SELECT revoked FROM refresh_tokens WHERE tenant_id = ?", Boolean.class, tenant))
        .isTrue();
    assertThatThrownBy(() -> purge.purgeTable(tenant, "users")).hasMessageContaining("not pending");

    requests.markTenantPendingDeletion(tenant, NOW, NOW.plusSeconds(3600));
    admin.update(
        "INSERT INTO task_comments (id, tenant_id, task_id, author_id, body, created_at,"
            + " updated_at, deleted) VALUES (?, ?, ?, ?, 'note', ?, ?, false)",
        UUID.randomUUID(),
        tenant,
        UUID.randomUUID(),
        user,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    assertThat(purge.purgeTable(tenant, "task_comments")).isEqualTo(1);
    assertThat(purge.purgeTable(tenant, "refresh_tokens")).isEqualTo(1);
    assertThat(purge.purgeTable(tenant, "users")).isEqualTo(1);
    assertThat(purge.purgeTable(tenant, "users")).isZero();
    assertThat(countWhere("users", tenant)).isZero();
    assertThat(countWhere("users", other)).isEqualTo(1);

    assertThat(purge.anonymiseTenant(tenant)).isEqualTo(1);
    assertThat(requests.findState(tenant)).contains(TenantDeletionState.DELETED);
    assertThat(admin.queryForObject("SELECT name FROM tenants WHERE id = ?", String.class, tenant))
        .isEqualTo("Deleted tenant");
    assertThat(admin.queryForObject("SELECT slug FROM tenants WHERE id = ?", String.class, tenant))
        .isEqualTo("deleted-" + tenant);
  }

  private static int countWhere(String table, UUID tenant) {
    Integer total =
        admin.queryForObject(
            "SELECT count(*) FROM " + table + " WHERE tenant_id = ?", Integer.class, tenant);
    return total == null ? 0 : total;
  }

  private static UUID requests(UUID tenant) {
    UUID id = UUID.randomUUID();
    requests.insertRequest(
        new TenantDeletionRequest(
            id, tenant, ADMIN, NOW, NOW.plusSeconds(3600), TenantDeletionStatus.READY, null, null),
        "digest-" + id,
        NOW.plusSeconds(3600));
    return id;
  }

  private static void revokeAll(UUID tenant) {
    admin.update("UPDATE refresh_tokens SET revoked = TRUE WHERE tenant_id = ?", tenant);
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
}
