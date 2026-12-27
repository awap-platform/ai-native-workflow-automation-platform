package com.awap.privacy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.domain.ErasureEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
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
 * Repository-level proof of the V82 schema statements (issue 651). Runs in the unit suite so the
 * SQL of the data subject request, step, evidence and subject erasure repositories is measured with
 * the same coverage report the quality gate reads; the full flow lives in ErasureIT.
 */
@Testcontainers(disabledWithoutDocker = true)
class ErasureRepositoryTest {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");
  private static final UUID ACTOR = UUID.randomUUID();

  private static JdbcTemplate admin;
  private static DataSubjectRequestRepository requests;
  private static ErasureStepRepository steps;
  private static ErasureEvidenceRepository evidence;
  private static SubjectErasureRepository subjects;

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
    requests = new DataSubjectRequestRepository(admin);
    steps = new ErasureStepRepository(admin);
    evidence = new ErasureEvidenceRepository(admin, new ObjectMapper());
    subjects = new SubjectErasureRepository(admin);
  }

  @Test
  void storesTheFullRequestLifecycle() {
    UUID tenant = tenant("lifecycle");
    UUID subject = user(tenant, "lifecycle@example.test");
    assertThat(requests.subjectExists(tenant, subject)).isTrue();
    assertThat(requests.subjectExists(tenant, UUID.randomUUID())).isFalse();

    UUID id = UUID.randomUUID();
    requests.insert(
        new DataSubjectRequest(
            id,
            tenant,
            subject,
            DataSubjectRequestType.ERASURE,
            DataSubjectRequestStatus.REQUESTED,
            ACTOR,
            NOW,
            null,
            null,
            null,
            null));
    DataSubjectRequest stored = requests.findById(tenant, id).orElseThrow();
    assertThat(stored.status()).isEqualTo(DataSubjectRequestStatus.REQUESTED);
    assertThat(stored.verifiedAt()).isNull();
    assertThat(stored.completedAt()).isNull();
    assertThat(requests.findById(UUID.randomUUID(), id)).isEmpty();

    requests.markVerified(tenant, id, ACTOR, NOW);
    stored = requests.findById(tenant, id).orElseThrow();
    assertThat(stored.status()).isEqualTo(DataSubjectRequestStatus.VERIFIED);
    assertThat(stored.verifiedBy()).isEqualTo(ACTOR);
    assertThat(stored.verifiedAt()).isEqualTo(NOW);
    assertThat(stored.verified()).isTrue();

    backdateFailure(tenant, id);
    requests.markInProgress(tenant, id);
    DataSubjectRequest inProgress = requests.findById(tenant, id).orElseThrow();
    assertThat(inProgress.status()).isEqualTo(DataSubjectRequestStatus.IN_PROGRESS);
    assertThat(inProgress.failureReason()).isNull();
    requests.markPartialFailure(tenant, id, "STEP: failed");
    stored = requests.findById(tenant, id).orElseThrow();
    assertThat(stored.status()).isEqualTo(DataSubjectRequestStatus.PARTIAL_FAILURE);
    assertThat(stored.failureReason()).isEqualTo("STEP: failed");

    requests.markCompleted(tenant, id, NOW.plusSeconds(60));
    stored = requests.findById(tenant, id).orElseThrow();
    assertThat(stored.status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(stored.completedAt()).isEqualTo(NOW.plusSeconds(60));
    assertThat(stored.failureReason()).isNull();
  }

  @Test
  void recordsStepsAndRoundTripsTheEvidenceCounts() {
    UUID tenant = tenant("evidence");
    UUID subject = user(tenant, "evidence@example.test");
    UUID requestId = UUID.randomUUID();
    requests.insert(
        new DataSubjectRequest(
            requestId,
            tenant,
            subject,
            DataSubjectRequestType.ERASURE,
            DataSubjectRequestStatus.VERIFIED,
            ACTOR,
            NOW,
            ACTOR,
            NOW,
            null,
            null));

    assertThat(steps.completedSteps(tenant, requestId)).isEmpty();
    steps.record(tenant, requestId, "USER_DELETED", 1, NOW);
    steps.record(tenant, requestId, "NOTIFICATIONS_ANONYMISED", 2, NOW.plusSeconds(1));
    Map<String, Integer> completed = steps.completedSteps(tenant, requestId);
    assertThat(completed)
        .containsEntry("USER_DELETED", 1)
        .containsEntry("NOTIFICATIONS_ANONYMISED", 2);

    Map<String, Integer> counts = new LinkedHashMap<>();
    counts.put("USER_DELETED", 1);
    counts.put("NOTIFICATIONS_ANONYMISED", 2);
    ErasureEvidence row =
        new ErasureEvidence(
            UUID.randomUUID(), requestId, tenant, "reference", NOW, ACTOR, counts, 3);
    evidence.insert(row);

    ErasureEvidence stored = evidence.findByRequestId(tenant, requestId).orElseThrow();
    assertThat(stored.id()).isEqualTo(row.id());
    assertThat(stored.tableCounts()).isEqualTo(counts);
    assertThat(stored.totalRows()).isEqualTo(3);
    assertThat(stored.subjectReference()).isEqualTo("reference");
    assertThat(stored.erasedAt()).isEqualTo(NOW);
    assertThat(stored.actorId()).isEqualTo(ACTOR);
    assertThat(evidence.findByRequestId(tenant, UUID.randomUUID())).isEmpty();
    assertThat(evidence.findByRequestId(UUID.randomUUID(), requestId)).isEmpty();
  }

  @Test
  void anonymisesAndDeletesOnlyTheRequestedSubject() {
    UUID tenant = tenant("subject");
    UUID otherTenant = tenant("subject-other");
    UUID subject = user(tenant, "subject.privacy@example.test");
    UUID other = user(tenant, "other.privacy@example.test");
    ssoIdentity(tenant, subject);
    refreshToken(tenant, subject);
    token(tenant, "subject.privacy@example.test");
    token(tenant, "other.privacy@example.test");
    comment(tenant, subject, "personal comment");
    copilot(tenant, subject);
    audit(tenant, subject);
    UUID file = file(tenant, subject);

    assertThat(subjects.anonymiseNotifications(tenant, subject, "erased:x")).isEqualTo(1);
    assertThat(subjects.deleteRefreshTokens(tenant, subject)).isEqualTo(1);
    assertThat(subjects.deleteSsoIdentities(tenant, subject)).isEqualTo(1);
    assertThat(
            subjects.anonymiseTaskComments(
                tenant, subject, UUID.fromString("00000000-0000-0000-0000-00000000e2a5")))
        .isEqualTo(1);
    assertThat(subjects.deleteCopilotTurns(tenant, subject)).isEqualTo(1);
    assertThat(
            subjects.anonymiseCopilotSessions(
                tenant, subject, UUID.fromString("00000000-0000-0000-0000-00000000e2a5")))
        .isEqualTo(1);
    assertThat(subjects.deleteUser(tenant, subject)).isEqualTo(1);
    assertThat(subjects.redactAuditEvents(tenant, subject)).isEqualTo(1);
    assertThat(subjects.findOwnedFileIds(tenant, subject)).containsExactly(file);

    assertThat(count("users", "id = ?", subject)).isZero();
    assertThat(count("users", "id = ?", other)).isEqualTo(1);
    assertThat(count("task_comments", "tenant_id = ? AND body = ?", tenant, "[erased]"))
        .isEqualTo(1);
    assertThat(count("task_comments", "tenant_id = ? AND body = ?", tenant, "personal comment"))
        .isZero();
    assertThat(
            count("notification_deliveries", "tenant_id = ? AND recipient = ?", tenant, "erased:x"))
        .isEqualTo(1);
    assertThat(
            count(
                "notification_deliveries",
                "tenant_id = ? AND recipient = ?",
                tenant,
                "other.privacy@example.test"))
        .isEqualTo(1);
    assertThat(count("organization_audit_events", "tenant_id = ? AND actor_id IS NULL", tenant))
        .isEqualTo(1);
    assertThat(count("data_subject_requests", "tenant_id = ?", otherTenant)).isZero();
  }

  private static void backdateFailure(UUID tenant, UUID id) {
    admin.update(
        "UPDATE data_subject_requests SET failure_reason = 'old' WHERE tenant_id = ? AND id = ?",
        tenant,
        id);
  }

  private static long count(String table, String where, Object... args) {
    Long total =
        admin.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Long.class, args);
    return total == null ? 0 : total;
  }

  private static UUID tenant(String slug) {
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

  private static void ssoIdentity(UUID tenant, UUID userId) {
    UUID provider = UUID.randomUUID();
    admin.update(
        "INSERT INTO sso_providers (id, tenant_id, protocol, display_name, created_at, updated_at)"
            + " VALUES (?, ?, 'OIDC', ?, ?, ?)",
        provider,
        tenant,
        "Provider " + provider,
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    admin.update(
        "INSERT INTO sso_identities (id, tenant_id, provider_id, user_id, external_subject,"
            + " created_at) VALUES (?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        provider,
        userId,
        "external-" + userId,
        Timestamp.from(NOW));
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

  private static void token(UUID tenant, String recipient) {
    admin.update(
        "INSERT INTO notification_deliveries (id, tenant_id, dedupe_key, channel, recipient,"
            + " template_key, status, attempts, created_at, updated_at, dedupe_expires_at)"
            + " VALUES (?, ?, ?, 'EMAIL', ?, 'task-assigned', 'SENT', 1, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        "key-" + UUID.randomUUID(),
        recipient,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        Timestamp.from(NOW.plusSeconds(3_600)));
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

  private static void copilot(UUID tenant, UUID creator) {
    UUID session = UUID.randomUUID();
    admin.update(
        "INSERT INTO copilot_sessions (id, tenant_id, title, created_by, created_at, updated_at,"
            + " archived, expires_at) VALUES (?, ?, 'Session', ?, ?, ?, false, ?)",
        session,
        tenant,
        creator,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        Timestamp.from(NOW.plusSeconds(86_400)));
    admin.update(
        "INSERT INTO copilot_turns (id, tenant_id, session_id, sequence, role, content,"
            + " content_hash, created_at) VALUES (?, ?, ?, 0, 'USER', 'turn', ?, ?)",
        UUID.randomUUID(),
        tenant,
        session,
        "hash-" + UUID.randomUUID(),
        Timestamp.from(NOW));
  }

  private static void audit(UUID tenant, UUID subject) {
    admin.update(
        "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id, action,"
            + " old_value, new_value, actor_id, created_at) VALUES (?, ?, 'USER', ?, 'USER_DELETED',"
            + " 'value', 'value', ?, ?)",
        UUID.randomUUID(),
        tenant,
        subject,
        subject,
        Timestamp.from(NOW));
  }

  private static UUID file(UUID tenant, UUID createdBy) {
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
    return id;
  }
}
