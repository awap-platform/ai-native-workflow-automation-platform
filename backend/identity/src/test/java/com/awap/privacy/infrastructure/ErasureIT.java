package com.awap.privacy.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.application.DataSubjectRequestService;
import com.awap.privacy.application.ErasureOutcome;
import com.awap.privacy.application.ErasureService;
import com.awap.privacy.application.SubjectErasureSideEffects;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.domain.ErasureEvidence;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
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
 * PostgreSQL integration proof for the data subject request schema and the erasure execution (issue
 * 651): RLS and policies, the append-only evidence table, a full erasure across the documented
 * tables, the redaction of retained audit rows, tenant isolation and resume after a failed step.
 */
@Testcontainers(disabledWithoutDocker = true)
class ErasureIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID VERIFIER = UUID.randomUUID();

  private static JdbcTemplate admin;
  private static DataSubjectRequestRepository requests;
  private static ErasureStepRepository steps;
  private static ErasureEvidenceRepository evidence;
  private static SubjectErasureRepository subjects;
  private static OrganizationAuditEventRepository audit;
  private static SubjectErasureSideEffects sideEffects;
  private static DataSubjectRequestService requestService;
  private static ErasureService erasureService;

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
    audit = jdbcAudit();
    sideEffects = mock(SubjectErasureSideEffects.class);
    when(sideEffects.evictCaches(any(), any())).thenReturn(1);
    when(sideEffects.deleteIndexEntries(any(), any())).thenReturn(2);
    Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    requestService = new DataSubjectRequestService(requests, audit, clock);
    erasureService =
        new ErasureService(requestService, requests, steps, evidence, subjects, sideEffects, clock);
  }

  @Test
  void migrationAddsTheRequestStepAndEvidenceTablesWithRlsAndAnAppendOnlyTrigger() {
    for (String table :
        List.of("data_subject_requests", "data_subject_request_steps", "erasure_evidence")) {
      Boolean rls =
          admin.queryForObject(
              "SELECT relrowsecurity FROM pg_class WHERE relname = ?", Boolean.class, table);
      Boolean forced =
          admin.queryForObject(
              "SELECT relforcerowsecurity FROM pg_class WHERE relname = ?", Boolean.class, table);
      assertThat(rls).as(table).isTrue();
      assertThat(forced).as(table).isTrue();
    }
    assertThat(policies("data_subject_requests")).isEqualTo(3);
    assertThat(policies("data_subject_request_steps")).isEqualTo(2);
    assertThat(policies("erasure_evidence")).isEqualTo(2);

    UUID tenant = createTenant("migration");
    UUID requestId = UUID.randomUUID();
    assertThatThrownBy(
            () ->
                admin.update(
                    "INSERT INTO data_subject_requests (id, tenant_id, subject_id, request_type,"
                        + " status, requested_by, requested_at)"
                        + " VALUES (?, ?, ?, 'ERASURE', 'VERIFIED', ?, ?)",
                    requestId,
                    tenant,
                    UUID.randomUUID(),
                    ACTOR,
                    Timestamp.from(NOW)))
        .isInstanceOf(RuntimeException.class);

    admin.update(
        "INSERT INTO data_subject_requests (id, tenant_id, subject_id, request_type, status,"
            + " requested_by, requested_at) VALUES (?, ?, ?, 'ERASURE', 'REQUESTED', ?, ?)",
        requestId,
        tenant,
        UUID.randomUUID(),
        ACTOR,
        Timestamp.from(NOW));
    UUID evidenceId = UUID.randomUUID();
    insertEvidence(evidenceId, requestId, tenant);
    assertThatThrownBy(() -> insertEvidence(UUID.randomUUID(), requestId, tenant))
        .isInstanceOf(RuntimeException.class);

    assertThatThrownBy(
            () ->
                admin.update(
                    "UPDATE erasure_evidence SET total_rows = 99 WHERE id = ?", evidenceId))
        .hasMessageContaining("append-only");
    assertThatThrownBy(() -> admin.update("DELETE FROM erasure_evidence WHERE id = ?", evidenceId))
        .hasMessageContaining("append-only");
  }

  @Test
  void completesAFullErasureAcrossTheDocumentedTablesAndLeavesOtherTenantsIntact() {
    UUID tenant = createTenant("erasure");
    UUID otherTenant = createTenant("other");
    String email = "subject." + tenant + "@erased.example";
    UUID subject = user(tenant, email);
    UUID colleague = user(tenant, "colleague." + tenant + "@kept.example");
    UUID otherSubject = user(otherTenant, "subject." + otherTenant + "@kept.example");
    ssoIdentity(tenant, subject);
    refreshToken(tenant, subject);
    UUID fileId = fileRecord(tenant, subject);
    comment(tenant, subject, "Reach me at " + email);
    comment(tenant, colleague, "Untouched comment");
    delivery(tenant, "key-subject-" + tenant, email);
    delivery(tenant, "key-colleague-" + tenant, "colleague." + tenant + "@kept.example");
    copilot(tenant, subject, "my address is " + email);
    copilot(tenant, colleague, "unrelated turn");
    auditEvent(tenant, "USER", subject, "USER_DELETED", email, subject);
    auditEvent(
        otherTenant,
        "USER",
        otherSubject,
        "USER_DELETED",
        "other." + otherTenant + "@kept.example",
        otherSubject);

    DataSubjectRequest created =
        requestService.create(
            tenant, tenant, "TENANT_ADMIN", ACTOR, subject, DataSubjectRequestType.ERASURE);
    requestService.verify(tenant, tenant, "TENANT_ADMIN", VERIFIER, created.id());
    ErasureOutcome outcome =
        erasureService.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, created.id());

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(outcome.request().completedAt()).isEqualTo(NOW);
    assertThat(outcome.evidence()).isNotNull();
    assertThat(outcome.evidence().tableCounts())
        .containsEntry("NOTIFICATIONS_ANONYMISED", 1)
        .containsEntry("REFRESH_TOKENS_DELETED", 1)
        .containsEntry("SSO_IDENTITIES_DELETED", 1)
        .containsEntry("TASK_COMMENTS_ANONYMISED", 1)
        .containsEntry("COPILOT_TURNS_DELETED", 1)
        .containsEntry("COPILOT_SESSIONS_ANONYMISED", 1)
        .containsEntry("USER_DELETED", 1)
        .containsEntry("AUDIT_ROWS_REDACTED", 1)
        .containsEntry("CACHES_EVICTED", 1)
        .containsEntry("INDEX_ENTRIES_DELETED", 2);
    assertThat(outcome.evidence().totalRows()).isEqualTo(11);

    assertThat(count("users", "id = ?", subject)).isZero();
    assertThat(count("sso_identities", "tenant_id = ?", tenant)).isZero();
    assertThat(count("refresh_tokens", "tenant_id = ?", tenant)).isZero();
    assertThat(count("copilot_turns", "tenant_id = ?", tenant)).isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT body FROM task_comments WHERE tenant_id = ? AND author_id = ?",
                String.class,
                tenant,
                ErasureService.ANONYMISED_ACTOR))
        .isEqualTo("[erased]");
    assertThat(count("task_comments", "tenant_id = ? AND author_id = ?", tenant, subject)).isZero();
    assertThat(
            admin.queryForObject(
                "SELECT recipient FROM notification_deliveries WHERE tenant_id = ? AND dedupe_key = ?",
                String.class,
                tenant,
                "key-subject-" + tenant))
        .isEqualTo("erased:" + created.id());
    assertThat(
            admin.queryForObject(
                "SELECT created_by FROM copilot_sessions WHERE tenant_id = ? AND title = ?",
                UUID.class,
                tenant,
                "erased session"))
        .isEqualTo(ErasureService.ANONYMISED_ACTOR);

    // The audit row is retained for the legal obligation with its personal fields redacted.
    assertThat(
            admin.queryForObject(
                "SELECT count(*) FROM organization_audit_events WHERE tenant_id = ? AND action = ?"
                    + " AND entity_id = ? AND actor_id IS NULL AND old_value IS NULL"
                    + " AND new_value IS NULL",
                Long.class,
                tenant,
                "USER_DELETED",
                subject))
        .isEqualTo(1);
    assertThat(personalOccurrences(tenant, email)).isZero();
    assertThat(subjects.findOwnedFileIds(tenant, subject)).containsExactly(fileId);

    // A second execution answers with the same evidence row and touches nothing.
    ErasureOutcome again =
        erasureService.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, created.id());
    assertThat(again.evidence().id()).isEqualTo(outcome.evidence().id());
    assertThat(count("erasure_evidence", "request_id = ?", created.id())).isEqualTo(1);
    assertThat(count("data_subject_request_steps", "request_id = ?", created.id())).isEqualTo(10);
    Optional<ErasureEvidence> stored = evidence.findByRequestId(tenant, created.id());
    assertThat(stored).isPresent();
    assertThat(stored.get().tableCounts()).isEqualTo(outcome.evidence().tableCounts());

    // The other tenant and the colleague keep their rows.
    assertThat(count("users", "id = ?", otherSubject)).isEqualTo(1);
    assertThat(count("users", "id = ?", colleague)).isEqualTo(1);
    assertThat(count("task_comments", "tenant_id = ? AND author_id = ?", tenant, colleague))
        .isEqualTo(1);
    assertThat(
            count(
                "notification_deliveries",
                "tenant_id = ? AND recipient = ?",
                tenant,
                "colleague." + tenant + "@kept.example"))
        .isEqualTo(1);
    assertThat(
            admin.queryForObject(
                "SELECT actor_id FROM organization_audit_events WHERE tenant_id = ? AND entity_id = ?",
                UUID.class,
                otherTenant,
                otherSubject))
        .isEqualTo(otherSubject);
  }

  @Test
  void resumesAfterAFailedStepWithoutDoubleCountingAndKeepsTheEvidenceSingle() {
    UUID tenant = createTenant("resume");
    String email = "resume." + tenant + "@erased.example";
    UUID subject = user(tenant, email);
    comment(tenant, subject, "erased " + email);
    copilot(tenant, subject, "content " + email);
    auditEvent(tenant, "USER", subject, "USER_DELETED", email, subject);
    when(sideEffects.deleteIndexEntries(tenant, subject))
        .thenThrow(new IllegalStateException("index down"))
        .thenReturn(2);

    DataSubjectRequest created =
        requestService.create(
            tenant, tenant, "TENANT_ADMIN", ACTOR, subject, DataSubjectRequestType.ERASURE);
    requestService.verify(tenant, tenant, "TENANT_ADMIN", VERIFIER, created.id());
    ErasureOutcome failed =
        erasureService.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, created.id());

    assertThat(failed.request().status()).isEqualTo(DataSubjectRequestStatus.PARTIAL_FAILURE);
    assertThat(failed.request().failureReason()).isEqualTo("INDEX_ENTRIES_DELETED: index down");
    assertThat(failed.evidence()).isNull();
    assertThat(count("erasure_evidence", "request_id = ?", created.id())).isZero();
    assertThat(count("data_subject_request_steps", "request_id = ?", created.id())).isEqualTo(9);
    assertThat(count("users", "id = ?", subject)).isZero();

    ErasureOutcome resumed =
        erasureService.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, created.id());

    assertThat(resumed.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(resumed.request().failureReason()).isNull();
    assertThat(count("erasure_evidence", "request_id = ?", created.id())).isEqualTo(1);
    assertThat(count("data_subject_request_steps", "request_id = ?", created.id())).isEqualTo(10);
    Integer recorded =
        admin.queryForObject(
            "SELECT sum(rows_affected) FROM data_subject_request_steps WHERE request_id = ?",
            Integer.class,
            created.id());
    assertThat(resumed.evidence().totalRows()).isEqualTo(recorded);
    assertThat(resumed.evidence().tableCounts())
        .containsEntry("CACHES_EVICTED", 1)
        .containsEntry("INDEX_ENTRIES_DELETED", 2)
        .containsEntry("USER_DELETED", 1);
  }

  @Test
  void redactsOnlyTheRequestedTenantAuditRows() {
    UUID tenant = createTenant("redact");
    UUID otherTenant = createTenant("redact-other");
    UUID sharedSubject = UUID.randomUUID();
    auditEvent(tenant, "USER", sharedSubject, "USER_DELETED", "first-value", sharedSubject);
    auditEvent(otherTenant, "USER", sharedSubject, "USER_DELETED", "second-value", sharedSubject);

    assertThat(subjects.redactAuditEvents(tenant, sharedSubject)).isEqualTo(1);
    assertThat(subjects.redactAuditEvents(tenant, sharedSubject)).isZero();

    assertThat(
            admin.queryForObject(
                "SELECT old_value FROM organization_audit_events WHERE tenant_id = ?",
                String.class,
                otherTenant))
        .isEqualTo("second-value");
  }

  private static long personalOccurrences(UUID tenant, String email) {
    long total = 0;
    total += count("users", "tenant_id = ? AND email = ?", tenant, email);
    total += count("task_comments", "tenant_id = ? AND body LIKE '%' || ? || '%'", tenant, email);
    total += count("notification_deliveries", "tenant_id = ? AND recipient = ?", tenant, email);
    total +=
        count("copilot_turns", "tenant_id = ? AND content LIKE '%' || ? || '%'", tenant, email);
    total +=
        count(
            "organization_audit_events",
            "tenant_id = ? AND (old_value = ? OR new_value = ?)",
            tenant,
            email,
            email);
    return total;
  }

  private static long count(String table, String where, Object... args) {
    Long total =
        admin.queryForObject("SELECT count(*) FROM " + table + " WHERE " + where, Long.class, args);
    return total == null ? 0 : total;
  }

  private static int policies(String table) {
    Integer count =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE tablename = ?", Integer.class, table);
    return count == null ? 0 : count;
  }

  private static void insertEvidence(UUID id, UUID requestId, UUID tenant) {
    admin.update(
        "INSERT INTO erasure_evidence (id, request_id, tenant_id, subject_reference, erased_at,"
            + " actor_id, table_counts, total_rows) VALUES (?, ?, ?, 'ref', ?, ?, '{}'::jsonb, 0)",
        id,
        requestId,
        tenant,
        Timestamp.from(NOW),
        ACTOR);
  }

  private static OrganizationAuditEventRepository jdbcAudit() {
    OrganizationAuditEventRepository repository = mock(OrganizationAuditEventRepository.class);
    doAnswer(
            invocation -> {
              OrganizationAuditEvent event = invocation.getArgument(0);
              admin.update(
                  "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id,"
                      + " action, old_value, new_value, actor_id, created_at)"
                      + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                  event.getId(),
                  event.getTenantId(),
                  event.getEntityType(),
                  event.getEntityId(),
                  event.getAction(),
                  event.getOldValue(),
                  event.getNewValue(),
                  event.getActorId(),
                  Timestamp.from(event.getCreatedAt()));
              return null;
            })
        .when(repository)
        .save(any());
    return repository;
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
            + " updated_at, deleted) VALUES (?, ?, ?, 'hash', 'Test User', 'EMPLOYEE', ?, ?, false)",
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

  private static UUID fileRecord(UUID tenant, UUID createdBy) {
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

  private static void delivery(UUID tenant, String dedupeKey, String recipient) {
    admin.update(
        "INSERT INTO notification_deliveries (id, tenant_id, dedupe_key, channel, recipient,"
            + " template_key, status, attempts, created_at, updated_at, dedupe_expires_at)"
            + " VALUES (?, ?, ?, 'EMAIL', ?, 'task-assigned', 'SENT', 1, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        dedupeKey,
        recipient,
        Timestamp.from(NOW),
        Timestamp.from(NOW),
        Timestamp.from(NOW.plusSeconds(3_600)));
  }

  private static void copilot(UUID tenant, UUID creator, String content) {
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
            + " content_hash, created_at) VALUES (?, ?, ?, 0, 'USER', ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        session,
        content,
        "hash-" + UUID.randomUUID(),
        Timestamp.from(NOW));
  }

  private static void auditEvent(
      UUID tenant, String entityType, UUID entityId, String action, String oldValue, UUID actorId) {
    admin.update(
        "INSERT INTO organization_audit_events (id, tenant_id, entity_type, entity_id, action,"
            + " old_value, new_value, actor_id, created_at) VALUES (?, ?, ?, ?, ?, ?, 'value', ?, ?)",
        UUID.randomUUID(),
        tenant,
        entityType,
        entityId,
        action,
        oldValue,
        actorId,
        Timestamp.from(NOW));
  }
}
