package com.awap.compliance;

import static com.awap.compliance.ComplianceTestSupport.count;
import static com.awap.compliance.ComplianceTestSupport.occurrences;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.application.DataSubjectRequestService;
import com.awap.privacy.application.ErasureOutcome;
import com.awap.privacy.application.ErasureService;
import com.awap.privacy.application.SubjectErasureSideEffects;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import com.awap.privacy.infrastructure.ErasureEvidenceRepository;
import com.awap.privacy.infrastructure.ErasureStepRepository;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * KVKK/GDPR erasure compliance matrix on real PostgreSQL (issue 658): seed personal data across
 * every documented table, run the verified erasure flow and assert which rows are deleted,
 * anonymised or retained, plus the unverified, tenant-scoped, resumable and personal-marker cases.
 */
@Testcontainers(disabledWithoutDocker = true)
class ErasureComplianceIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID VERIFIER = UUID.randomUUID();
  private static final UUID ANONYMISED = ErasureService.ANONYMISED_ACTOR;

  private static JdbcTemplate admin;
  private static DataSubjectRequestRepository requests;
  private static ErasureStepRepository steps;
  private static ErasureEvidenceRepository evidence;
  private static SubjectErasureRepository subjects;
  private static OrganizationAuditEventRepository audit;
  private static DataSubjectRequestService requestService;

  private static final class RecordingSideEffects implements SubjectErasureSideEffects {
    private final AtomicBoolean failIndexOnce = new AtomicBoolean();
    private int cacheEvictions;
    private int indexCalls;
    private int indexDeleted;

    @Override
    public int evictCaches(UUID tenantId, UUID subjectId) {
      cacheEvictions += 1;
      return 1;
    }

    @Override
    public int deleteIndexEntries(UUID tenantId, UUID subjectId) {
      indexCalls += 1;
      if (failIndexOnce.compareAndSet(true, false)) {
        throw new IllegalStateException("index down");
      }
      indexDeleted += 1;
      return 1;
    }
  }

  @BeforeAll
  static void migrate() {
    admin = ComplianceTestSupport.migrate(POSTGRES);
    requests = new DataSubjectRequestRepository(admin);
    steps = new ErasureStepRepository(admin);
    evidence = new ErasureEvidenceRepository(admin, new ObjectMapper());
    subjects = new SubjectErasureRepository(admin);
    audit = mock(OrganizationAuditEventRepository.class);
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
        .when(audit)
        .save(any());
    requestService =
        new DataSubjectRequestService(requests, audit, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static ErasureService service(SubjectErasureSideEffects sideEffects) {
    return new ErasureService(
        requestService,
        requests,
        steps,
        evidence,
        subjects,
        sideEffects,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static DataSubjectRequest verifiedRequest(UUID tenant, UUID subject) {
    DataSubjectRequest created =
        requestService.create(
            tenant, tenant, "TENANT_ADMIN", ACTOR, subject, DataSubjectRequestType.ERASURE);
    return requestService.verify(tenant, tenant, "TENANT_ADMIN", VERIFIER, created.id());
  }

  @Test
  void erasesASeededSubjectAndAssertsDeletedAnonymisedAndRetainedRowsPerTable() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "erasure-matrix", NOW);
    UUID otherTenant = ComplianceTestSupport.createTenant(admin, "erasure-other", NOW);
    String marker = "subject." + tenant + "@erased.example";
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(admin, tenant, marker, NOW);
    ComplianceTestSupport.Seed colleague =
        ComplianceTestSupport.seedSubject(
            admin, tenant, "colleague." + tenant + "@kept.example", NOW);
    ComplianceTestSupport.Seed other =
        ComplianceTestSupport.seedSubject(
            admin, otherTenant, "other." + tenant + "@kept.example", NOW);
    RecordingSideEffects sideEffects = new RecordingSideEffects();
    DataSubjectRequest verified = verifiedRequest(tenant, subject.userId());

    Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    logs.start();
    root.addAppender(logs);
    ErasureOutcome outcome;
    try {
      outcome = service(sideEffects).execute(tenant, tenant, "TENANT_ADMIN", ACTOR, verified.id());
    } finally {
      root.detachAppender(logs);
      logs.stop();
    }

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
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
        .containsEntry("INDEX_ENTRIES_DELETED", 1)
        .hasSize(10);
    assertThat(outcome.evidence().totalRows()).isEqualTo(10);
    assertThat(count(admin, "data_subject_request_steps", "request_id = ?", verified.id()))
        .isEqualTo(10);
    assertThat(count(admin, "erasure_evidence", "request_id = ?", verified.id())).isEqualTo(1);

    // Hard deleted: identity, SSO, refresh token, copilot turns for the subject and the user row.
    assertThat(count(admin, "users", "id = ?", subject.userId())).isZero();
    assertThat(count(admin, "sso_identities", "user_id = ?", subject.userId())).isZero();
    assertThat(count(admin, "refresh_tokens", "user_id = ?", subject.userId())).isZero();
    assertThat(count(admin, "copilot_turns", "tenant_id = ?", tenant)).isEqualTo(1);

    // Anonymised: notifications, task comments, copilot sessions and redacted audit rows.
    assertThat(
            admin.queryForObject(
                "SELECT recipient FROM notification_deliveries WHERE tenant_id = ? AND dedupe_key = ?",
                String.class,
                tenant,
                "key-" + subject.userId()))
        .isEqualTo("erased:" + verified.id());
    assertThat(
            admin.queryForObject(
                "SELECT body FROM task_comments WHERE tenant_id = ? AND id = ?",
                String.class,
                tenant,
                subject.commentId()))
        .isEqualTo("[erased]");
    assertThat(
            admin.queryForObject(
                "SELECT author_id FROM task_comments WHERE tenant_id = ? AND id = ?",
                UUID.class,
                tenant,
                subject.commentId()))
        .isEqualTo(ANONYMISED);
    assertThat(
            admin.queryForObject(
                "SELECT created_by FROM copilot_sessions WHERE tenant_id = ? AND id = ?",
                UUID.class,
                tenant,
                subject.copilotSessionId()))
        .isEqualTo(ANONYMISED);
    assertThat(
            count(
                admin,
                "organization_audit_events",
                "tenant_id = ? AND entity_id = ? AND actor_id IS NULL AND old_value IS NULL"
                    + " AND new_value IS NULL",
                tenant,
                subject.userId()))
        .isEqualTo(1);

    // Retained: the subject's workflow rows and file record are owned by retention/file lifecycle,
    // other tenants and colleague rows are untouched, and no personal marker remains.
    assertThat(count(admin, "workflow_instances", "id = ?", subject.workflowId())).isEqualTo(1);
    assertThat(count(admin, "form_submissions", "id = ?", subject.submissionId())).isEqualTo(1);
    assertThat(count(admin, "tasks", "id = ?", subject.taskId())).isEqualTo(1);
    assertThat(count(admin, "task_attachments", "id = ?", subject.attachmentId())).isEqualTo(1);
    assertThat(count(admin, "execution_logs", "id = ?", subject.executionLogId())).isEqualTo(1);
    assertThat(count(admin, "file_records", "id = ?", subject.fileId())).isEqualTo(1);
    assertThat(count(admin, "users", "id = ?", colleague.userId())).isEqualTo(1);
    assertThat(count(admin, "users", "id = ?", other.userId())).isEqualTo(1);
    assertThat(count(admin, "task_comments", "id = ?", colleague.commentId())).isEqualTo(1);
    assertThat(
            count(admin, "notification_deliveries", "dedupe_key = ?", "key-" + colleague.userId()))
        .isEqualTo(1);
    assertThat(count(admin, "copilot_turns", "tenant_id = ?", otherTenant)).isEqualTo(1);
    assertThat(occurrences(admin, tenant, marker)).isZero();
    assertThat(count(admin, "users", "email = ?", "other." + tenant + "@kept.example"))
        .isEqualTo(1);
    assertThat(sideEffects.cacheEvictions).isEqualTo(1);
    assertThat(sideEffects.indexDeleted).isEqualTo(1);
    assertThat(logs.list)
        .allSatisfy(event -> assertThat(event.getFormattedMessage()).doesNotContain(marker));
  }

  @Test
  void unverifiedRequestChangesNoRows() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "unverified", NOW);
    String marker = "unverified." + tenant + "@erased.example";
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(admin, tenant, marker, NOW);
    DataSubjectRequest created =
        requestService.create(
            tenant,
            tenant,
            "TENANT_ADMIN",
            ACTOR,
            subject.userId(),
            DataSubjectRequestType.ERASURE);
    long before = count(admin, "users", "tenant_id = ?", tenant);
    RecordingSideEffects sideEffects = new RecordingSideEffects();

    assertThatThrownBy(
            () -> service(sideEffects).execute(tenant, tenant, "TENANT_ADMIN", ACTOR, created.id()))
        .isInstanceOf(AwapException.class)
        .satisfies(error -> assertThat(((AwapException) error).status().value()).isEqualTo(409));

    assertThat(count(admin, "users", "tenant_id = ?", tenant)).isEqualTo(before);
    assertThat(count(admin, "users", "id = ?", subject.userId())).isEqualTo(1);
    assertThat(count(admin, "task_comments", "id = ?", subject.commentId())).isEqualTo(1);
    assertThat(count(admin, "copilot_turns", "tenant_id = ?", tenant)).isEqualTo(1);
    assertThat(count(admin, "data_subject_request_steps", "request_id = ?", created.id())).isZero();
    assertThat(count(admin, "erasure_evidence", "request_id = ?", created.id())).isZero();
    assertThat(sideEffects.cacheEvictions).isZero();
    assertThat(
            count(
                admin,
                "task_comments",
                "tenant_id = ? AND body LIKE '%' || ? || '%'",
                tenant,
                marker))
        .isEqualTo(1);
  }

  @Test
  void crossTenantAndCrossSubjectRequestsChangeOnlyTheirTarget() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "cross-target", NOW);
    UUID otherTenant = ComplianceTestSupport.createTenant(admin, "cross-foreign", NOW);
    String marker = "target." + tenant + "@erased.example";
    ComplianceTestSupport.Seed target =
        ComplianceTestSupport.seedSubject(admin, tenant, marker, NOW);
    ComplianceTestSupport.Seed sibling =
        ComplianceTestSupport.seedSubject(
            admin, tenant, "sibling." + tenant + "@kept.example", NOW);
    ComplianceTestSupport.Seed foreign =
        ComplianceTestSupport.seedSubject(
            admin, otherTenant, "foreign." + otherTenant + "@kept.example", NOW);
    RecordingSideEffects sideEffects = new RecordingSideEffects();

    assertThatThrownBy(
            () ->
                requestService.create(
                    tenant,
                    otherTenant,
                    "TENANT_ADMIN",
                    ACTOR,
                    target.userId(),
                    DataSubjectRequestType.ERASURE))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    assertThat(count(admin, "users", "id = ?", target.userId())).isEqualTo(1);

    DataSubjectRequest verified = verifiedRequest(tenant, target.userId());
    ErasureOutcome outcome =
        service(sideEffects).execute(tenant, tenant, "TENANT_ADMIN", ACTOR, verified.id());

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(count(admin, "users", "id = ?", target.userId())).isZero();
    assertThat(count(admin, "users", "id = ?", sibling.userId())).isEqualTo(1);
    assertThat(count(admin, "users", "id = ?", foreign.userId())).isEqualTo(1);
    assertThat(count(admin, "task_comments", "id = ?", sibling.commentId())).isEqualTo(1);
    assertThat(count(admin, "copilot_turns", "tenant_id = ?", tenant)).isEqualTo(1);
    assertThat(count(admin, "task_comments", "tenant_id = ?", otherTenant)).isEqualTo(1);
    assertThat(occurrences(admin, tenant, marker)).isZero();
    assertThat(count(admin, "users", "email = ?", "foreign." + otherTenant + "@kept.example"))
        .isEqualTo(1);
  }

  @Test
  void resumesAFailedStepWithoutDoubleCountingAndClearsThePersonalMarker() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "erasure-resume", NOW);
    String marker = "resume." + tenant + "@erased.example";
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(admin, tenant, marker, NOW);
    RecordingSideEffects sideEffects = new RecordingSideEffects();
    sideEffects.failIndexOnce.set(true);
    DataSubjectRequest verified = verifiedRequest(tenant, subject.userId());
    ErasureService service = service(sideEffects);

    ErasureOutcome failed = service.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, verified.id());
    assertThat(failed.request().status()).isEqualTo(DataSubjectRequestStatus.PARTIAL_FAILURE);
    assertThat(failed.request().failureReason()).contains("INDEX_ENTRIES_DELETED: index down");
    assertThat(failed.evidence()).isNull();
    assertThat(count(admin, "data_subject_request_steps", "request_id = ?", verified.id()))
        .isEqualTo(9);
    assertThat(count(admin, "erasure_evidence", "request_id = ?", verified.id())).isZero();
    assertThat(count(admin, "users", "id = ?", subject.userId())).isZero();

    ErasureOutcome resumed = service.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, verified.id());
    assertThat(resumed.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(resumed.request().failureReason()).isNull();
    assertThat(count(admin, "data_subject_request_steps", "request_id = ?", verified.id()))
        .isEqualTo(10);
    assertThat(count(admin, "erasure_evidence", "request_id = ?", verified.id())).isEqualTo(1);
    Integer recorded =
        admin.queryForObject(
            "SELECT sum(rows_affected) FROM data_subject_request_steps WHERE request_id = ?",
            Integer.class,
            verified.id());
    assertThat(resumed.evidence().totalRows()).isEqualTo(recorded);
    assertThat(resumed.evidence().erasedAt()).isEqualTo(NOW);
    assertThat(resumed.evidence().tableCounts().get("USER_DELETED")).isEqualTo(1);
    assertThat(sideEffects.cacheEvictions).isEqualTo(1);
    assertThat(sideEffects.indexCalls).isEqualTo(2);
    assertThat(occurrences(admin, tenant, marker)).isZero();

    // A repeated execution answers with the same evidence and leaves the counters untouched.
    ErasureOutcome replay = service.execute(tenant, tenant, "TENANT_ADMIN", ACTOR, verified.id());
    assertThat(replay.evidence().id()).isEqualTo(resumed.evidence().id());
    assertThat(count(admin, "data_subject_request_steps", "request_id = ?", verified.id()))
        .isEqualTo(10);
  }
}
