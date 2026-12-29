package com.awap.compliance;

import static com.awap.compliance.ComplianceTestSupport.count;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.common.api.RateLimitedException;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.application.DataSubjectRequestService;
import com.awap.privacy.application.ErasureRequestRateLimiter;
import com.awap.privacy.application.ErasureService;
import com.awap.privacy.application.SubjectErasureSideEffects;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import com.awap.privacy.infrastructure.ErasureEvidenceRepository;
import com.awap.privacy.infrastructure.ErasureStepRepository;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import com.awap.privacy.interfaces.api.DataSubjectRequestController;
import com.awap.privacy.interfaces.api.DataSubjectRequestController.CreateRequest;
import com.awap.privacy.interfaces.api.DataSubjectRequestController.DataSubjectRequestResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Authorization and tenancy matrix for the data subject request endpoints (issue 658): a verified
 * tenant admin can complete an erasure, non-admins and foreign tenants get 403, and the per-actor
 * rate limit returns 429.
 */
@Testcontainers(disabledWithoutDocker = true)
class ComplianceAuthorizationIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID VERIFIER = UUID.randomUUID();

  private static JdbcTemplate admin;
  private static DataSubjectRequestRepository requests;
  private static ErasureStepRepository steps;
  private static ErasureEvidenceRepository evidence;
  private static SubjectErasureRepository subjects;
  private static DataSubjectRequestService requestService;
  private static ErasureService erasureService;

  @BeforeAll
  static void migrate() {
    admin = ComplianceTestSupport.migrate(POSTGRES);
    requests = new DataSubjectRequestRepository(admin);
    steps = new ErasureStepRepository(admin);
    evidence = new ErasureEvidenceRepository(admin, new ObjectMapper());
    subjects = new SubjectErasureRepository(admin);
    OrganizationAuditEventRepository audit = mock(OrganizationAuditEventRepository.class);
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
    SubjectErasureSideEffects sideEffects =
        new SubjectErasureSideEffects() {
          @Override
          public int evictCaches(UUID tenantId, UUID subjectId) {
            return 1;
          }

          @Override
          public int deleteIndexEntries(UUID tenantId, UUID subjectId) {
            return 1;
          }
        };
    erasureService =
        new ErasureService(
            requestService,
            requests,
            steps,
            evidence,
            subjects,
            sideEffects,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  private static DataSubjectRequestController controller(ErasureRequestRateLimiter limiter) {
    return new DataSubjectRequestController(requestService, erasureService, limiter);
  }

  @Test
  void allowsTheVerifiedTenantAdminErasureRequestAndCompletesIt() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "auth-allowed", NOW);
    String marker = "allowed." + tenant + "@erased.example";
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(admin, tenant, marker, NOW);
    ComplianceTestSupport.Seed sibling =
        ComplianceTestSupport.seedSubject(
            admin, tenant, "sibling." + tenant + "@kept.example", NOW);
    TenantContext.set(tenant, ADMIN, "TENANT_ADMIN");
    DataSubjectRequestController controller = controller(ErasureRequestRateLimiter.disabled());

    DataSubjectRequestResponse created =
        controller.create(null, new CreateRequest(subject.userId(), "erasure"));
    assertThat(created.status()).isEqualTo("REQUESTED");
    DataSubjectRequestResponse verified = controller.verify(created.id(), null).getBody();
    assertThat(verified).isNotNull();
    assertThat(verified.status()).isEqualTo("VERIFIED");
    var executed = controller.execute(created.id(), null).getBody();
    assertThat(executed).isNotNull();
    assertThat(executed.request().status()).isEqualTo("COMPLETED");
    assertThat(executed.evidence()).isNotNull();
    assertThat(executed.evidence().tableCounts()).hasSize(10);
    assertThat(count(admin, "users", "id = ?", subject.userId())).isZero();
    assertThat(count(admin, "users", "id = ?", sibling.userId())).isEqualTo(1);
    assertThat(count(admin, "erasure_evidence", "request_id = ?", created.id())).isEqualTo(1);
    TenantContext.set(tenant, VERIFIER, "SYSTEM_ADMIN");
    DataSubjectRequestResponse read = controller.get(created.id(), null).getBody();
    assertThat(read).isNotNull();
    assertThat(read.status()).isEqualTo("COMPLETED");
  }

  @Test
  void returns403ForNonAdminAndForeignTenantWithoutChangingRows() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "auth-denied", NOW);
    UUID foreign = ComplianceTestSupport.createTenant(admin, "auth-foreign", NOW);
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(
            admin, tenant, "denied." + tenant + "@erased.example", NOW);
    ComplianceTestSupport.Seed foreignSubject =
        ComplianceTestSupport.seedSubject(
            admin, foreign, "foreign." + foreign + "@kept.example", NOW);
    DataSubjectRequestController controller = controller(ErasureRequestRateLimiter.disabled());

    TenantContext.set(tenant, ADMIN, "EMPLOYEE");
    assertThatThrownBy(
            () -> controller.create(null, new CreateRequest(subject.userId(), "erasure")))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> {
              assertThat(((AwapException) error).status().value()).isEqualTo(403);
              assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
            });

    TenantContext.set(tenant, ADMIN, "TENANT_ADMIN");
    assertThatThrownBy(
            () -> controller.create(foreign, new CreateRequest(foreignSubject.userId(), "erasure")))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error -> {
              assertThat(((AwapException) error).status().value()).isEqualTo(403);
              assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
            });

    TenantContext.set(tenant, ADMIN, "TENANT_ADMIN");
    assertThatThrownBy(() -> controller.get(UUID.randomUUID(), foreign))
        .isInstanceOf(AwapException.class)
        .satisfies(error -> assertThat(((AwapException) error).status().value()).isEqualTo(403));

    assertThat(count(admin, "users", "id = ?", subject.userId())).isEqualTo(1);
    assertThat(count(admin, "users", "id = ?", foreignSubject.userId())).isEqualTo(1);
    assertThat(count(admin, "data_subject_requests", "tenant_id = ?", tenant)).isZero();
  }

  @Test
  void returns429PastTheRateLimitAndAllowsADifferentActor() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "auth-limit", NOW);
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(
            admin, tenant, "limited." + tenant + "@erased.example", NOW);
    TenantContext.set(tenant, ADMIN, "TENANT_ADMIN");
    DataSubjectRequestController limited = controller(new ErasureRequestRateLimiter(true, 1, 60));

    DataSubjectRequestResponse first =
        limited.create(null, new CreateRequest(subject.userId(), "erasure"));
    assertThat(first.status()).isEqualTo("REQUESTED");
    assertThatThrownBy(() -> limited.create(null, new CreateRequest(subject.userId(), "erasure")))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(
            error -> {
              RateLimitedException rateLimited = (RateLimitedException) error;
              assertThat(rateLimited.status().value()).isEqualTo(429);
              assertThat(rateLimited.retryAfterSeconds()).isEqualTo(60);
              assertThat(rateLimited.errorCode())
                  .isEqualTo(ErrorCode.DATA_SUBJECT_REQUEST_RATE_LIMITED);
            });
    assertThatThrownBy(() -> limited.verify(first.id(), null))
        .isInstanceOf(RateLimitedException.class);

    TenantContext.set(tenant, VERIFIER, "TENANT_ADMIN");
    DataSubjectRequestResponse otherActor =
        limited.create(null, new CreateRequest(subject.userId(), "erasure"));
    assertThat(otherActor.status()).isEqualTo("REQUESTED");
  }

  @Test
  void rejectsAnAccessRequestExecutionAndAnUnverifiedRequest() {
    UUID tenant = ComplianceTestSupport.createTenant(admin, "auth-access", NOW);
    ComplianceTestSupport.Seed subject =
        ComplianceTestSupport.seedSubject(admin, tenant, "access." + tenant + "@kept.example", NOW);
    TenantContext.set(tenant, ADMIN, "TENANT_ADMIN");
    DataSubjectRequestController controller = controller(ErasureRequestRateLimiter.disabled());

    DataSubjectRequestResponse access =
        controller.create(null, new CreateRequest(subject.userId(), "access"));
    assertThat(access.type()).isEqualTo("ACCESS");
    controller.verify(access.id(), null);
    assertThatThrownBy(() -> controller.execute(access.id(), null))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode())
                    .isEqualTo(ErrorCode.VALIDATION_FAILED));

    DataSubjectRequestResponse erasure =
        controller.create(null, new CreateRequest(subject.userId(), "erasure"));
    assertThatThrownBy(() -> controller.execute(erasure.id(), null))
        .isInstanceOf(AwapException.class)
        .satisfies(error -> assertThat(((AwapException) error).status().value()).isEqualTo(409));
    assertThat(count(admin, "users", "id = ?", subject.userId())).isEqualTo(1);
  }
}
