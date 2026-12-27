package com.awap.privacy.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.common.api.RateLimitedException;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.application.DataSubjectRequestService;
import com.awap.privacy.application.ErasureRequestRateLimiter;
import com.awap.privacy.application.ErasureService;
import com.awap.privacy.application.SubjectErasureSideEffects;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import com.awap.privacy.infrastructure.ErasureEvidenceRepository;
import com.awap.privacy.infrastructure.ErasureStepRepository;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import com.awap.privacy.interfaces.api.DataSubjectRequestController.CreateRequest;
import com.awap.privacy.interfaces.api.DataSubjectRequestController.DataSubjectRequestResponse;
import com.awap.privacy.interfaces.api.DataSubjectRequestController.ErasureResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DataSubjectRequestControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID SUBJECT = UUID.randomUUID();
  private static final UUID REQUEST_ID = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

  private final DataSubjectRequestRepository repository = mock(DataSubjectRequestRepository.class);
  private final ErasureStepRepository stepRepository = mock(ErasureStepRepository.class);
  private final ErasureEvidenceRepository evidenceRepository =
      mock(ErasureEvidenceRepository.class);
  private final SubjectErasureRepository subjectRepository = mock(SubjectErasureRepository.class);
  private final SubjectErasureSideEffects sideEffects = mock(SubjectErasureSideEffects.class);
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private DataSubjectRequestController controller(ErasureRequestRateLimiter limiter) {
    DataSubjectRequestService requestService =
        new DataSubjectRequestService(
            repository, mock(OrganizationAuditEventRepository.class), clock);
    ErasureService erasureService =
        new ErasureService(
            requestService,
            repository,
            stepRepository,
            evidenceRepository,
            subjectRepository,
            sideEffects,
            clock);
    return new DataSubjectRequestController(requestService, erasureService, limiter);
  }

  private final DataSubjectRequestController controller =
      controller(ErasureRequestRateLimiter.disabled());

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void createsVerifiesExecutesAndReadsARequestForTheTenantAdmin() {
    when(repository.subjectExists(TENANT, SUBJECT)).thenReturn(true);
    DataSubjectRequestResponse created =
        controller.create(null, new CreateRequest(SUBJECT, "erasure"));
    assertThat(created.status()).isEqualTo("REQUESTED");
    assertThat(created.type()).isEqualTo("ERASURE");
    assertThat(created.subjectId()).isEqualTo(SUBJECT);
    assertThat(created.requestedAt()).isEqualTo(NOW);

    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.REQUESTED, null)));
    DataSubjectRequestResponse verified = controller.verify(REQUEST_ID, null).getBody();
    assertThat(verified).isNotNull();
    assertThat(verified.status()).isEqualTo("VERIFIED");
    assertThat(verified.verifiedBy()).isEqualTo(ACTOR);

    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.VERIFIED, ACTOR)));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    ErasureResponse executed = controller.execute(REQUEST_ID, null).getBody();
    assertThat(executed).isNotNull();
    assertThat(executed.request().status()).isEqualTo("COMPLETED");
    assertThat(executed.evidence()).isNotNull();
    assertThat(executed.evidence().totalRows()).isZero();
    assertThat(executed.evidence().actorId()).isEqualTo(ACTOR);
    assertThat(executed.evidence().subjectReference()).isNotBlank();
    assertThat(executed.evidence().tableCounts()).hasSize(10);

    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.COMPLETED, ACTOR)));
    DataSubjectRequestResponse read = controller.get(REQUEST_ID, null).getBody();
    assertThat(read).isNotNull();
    assertThat(read.status()).isEqualTo("COMPLETED");
  }

  @Test
  void mapsAPartialErasureWithANullEvidenceAndSupportsASystemAdminTenant() {
    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.VERIFIED, ACTOR)));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(subjectRepository.deleteSsoIdentities(TENANT, SUBJECT))
        .thenThrow(new IllegalStateException("sso delete failed"));

    ErasureResponse executed = controller.execute(REQUEST_ID, null).getBody();
    assertThat(executed).isNotNull();
    assertThat(executed.request().status()).isEqualTo("PARTIAL_FAILURE");
    assertThat(executed.request().failureReason()).contains("SSO_IDENTITIES_DELETED");
    assertThat(executed.evidence()).isNull();

    TenantContext.set(TENANT, ACTOR, "SYSTEM_ADMIN");
    when(repository.subjectExists(OTHER, SUBJECT)).thenReturn(true);
    DataSubjectRequestResponse foreign =
        controller.create(OTHER, new CreateRequest(SUBJECT, "access"));
    assertThat(foreign.tenantId()).isEqualTo(OTHER);
    assertThat(foreign.type()).isEqualTo("ACCESS");
  }

  @Test
  void rejectsANonAdminCallerAForeignTenantAndAMalformedType() {
    TenantContext.set(TENANT, ACTOR, "EMPLOYEE");
    assertThatThrownBy(() -> controller.create(null, new CreateRequest(SUBJECT, "erasure")))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
    assertThatThrownBy(() -> controller.create(OTHER, new CreateRequest(SUBJECT, "erasure")))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    assertThatThrownBy(() -> controller.create(null, new CreateRequest(SUBJECT, "summary")))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThatThrownBy(() -> controller.create(null, new CreateRequest(SUBJECT, null)))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
  }

  @Test
  void enforcesTheRateLimitWith429AndRequiresAuthentication() {
    DataSubjectRequestController limited = controller(new ErasureRequestRateLimiter(true, 1, 60));
    when(repository.subjectExists(TENANT, SUBJECT)).thenReturn(true);
    assertThat(limited.create(null, new CreateRequest(SUBJECT, "erasure")).status())
        .isEqualTo("REQUESTED");
    assertThatThrownBy(() -> limited.create(null, new CreateRequest(SUBJECT, "erasure")))
        .isInstanceOf(RateLimitedException.class)
        .satisfies(
            ex -> {
              RateLimitedException rateLimited = (RateLimitedException) ex;
              assertThat(rateLimited.status().value()).isEqualTo(429);
              assertThat(rateLimited.retryAfterSeconds()).isEqualTo(60);
              assertThat(rateLimited.errorCode())
                  .isEqualTo(ErrorCode.DATA_SUBJECT_REQUEST_RATE_LIMITED);
            });

    TenantContext.clear();
    assertThatThrownBy(() -> controller.get(REQUEST_ID, null))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.UNAUTHORIZED);
  }

  private static DataSubjectRequest request(DataSubjectRequestStatus status, UUID verifiedBy) {
    return new DataSubjectRequest(
        REQUEST_ID,
        TENANT,
        SUBJECT,
        DataSubjectRequestType.ERASURE,
        status,
        ACTOR,
        Instant.parse("2026-12-19T10:00:00Z"),
        verifiedBy,
        verifiedBy == null ? null : Instant.parse("2026-12-19T11:00:00Z"),
        status == DataSubjectRequestStatus.COMPLETED ? NOW : null,
        null);
  }
}
