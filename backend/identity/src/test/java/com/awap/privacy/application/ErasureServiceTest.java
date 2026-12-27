package com.awap.privacy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.domain.ErasureEvidence;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import com.awap.privacy.infrastructure.ErasureEvidenceRepository;
import com.awap.privacy.infrastructure.ErasureStepRepository;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ErasureServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID SUBJECT = UUID.randomUUID();
  private static final UUID REQUEST_ID = UUID.randomUUID();
  private static final UUID VERIFIER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

  private final DataSubjectRequestService requests = mock(DataSubjectRequestService.class);
  private final DataSubjectRequestRepository requestRepository =
      mock(DataSubjectRequestRepository.class);
  private final ErasureStepRepository stepRepository = mock(ErasureStepRepository.class);
  private final ErasureEvidenceRepository evidenceRepository =
      mock(ErasureEvidenceRepository.class);
  private final SubjectErasureRepository subjectRepository = mock(SubjectErasureRepository.class);
  private final SubjectErasureSideEffects sideEffects = mock(SubjectErasureSideEffects.class);
  private final ErasureService service =
      new ErasureService(
          requests,
          requestRepository,
          stepRepository,
          evidenceRepository,
          subjectRepository,
          sideEffects,
          Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void stubEachStep() {
    when(subjectRepository.anonymiseNotifications(eq(TENANT), eq(SUBJECT), anyString()))
        .thenReturn(1);
    when(subjectRepository.deleteRefreshTokens(TENANT, SUBJECT)).thenReturn(1);
    when(subjectRepository.deleteSsoIdentities(TENANT, SUBJECT)).thenReturn(1);
    when(subjectRepository.anonymiseTaskComments(TENANT, SUBJECT, ErasureService.ANONYMISED_ACTOR))
        .thenReturn(1);
    when(subjectRepository.deleteCopilotTurns(TENANT, SUBJECT)).thenReturn(1);
    when(subjectRepository.anonymiseCopilotSessions(
            TENANT, SUBJECT, ErasureService.ANONYMISED_ACTOR))
        .thenReturn(1);
    when(subjectRepository.deleteUser(TENANT, SUBJECT)).thenReturn(1);
    when(subjectRepository.redactAuditEvents(TENANT, SUBJECT)).thenReturn(1);
    when(sideEffects.evictCaches(TENANT, SUBJECT)).thenReturn(1);
    when(sideEffects.deleteIndexEntries(TENANT, SUBJECT)).thenReturn(3);
  }

  @Test
  void completesAVerifiedErasureAcrossTheTablesAndWritesOneEvidenceRow() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.VERIFIED, VERIFIER));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(new LinkedHashMap<>());

    ErasureOutcome outcome = service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(outcome.request().completedAt()).isEqualTo(NOW);
    assertThat(outcome.evidence()).isNotNull();
    assertThat(outcome.evidence().totalRows()).isEqualTo(12);
    assertThat(outcome.evidence().tableCounts())
        .containsEntry("NOTIFICATIONS_ANONYMISED", 1)
        .containsEntry("USER_DELETED", 1)
        .containsEntry("CACHES_EVICTED", 1)
        .containsEntry("INDEX_ENTRIES_DELETED", 3)
        .hasSize(ErasureStep.values().length);
    assertThat(outcome.evidence().actorId()).isEqualTo(ACTOR);
    assertThat(outcome.evidence().subjectReference())
        .hasSize(36)
        .doesNotContain(SUBJECT.toString());
    verify(subjectRepository).deleteUser(TENANT, SUBJECT);
    verify(subjectRepository).deleteSsoIdentities(TENANT, SUBJECT);
    verify(subjectRepository)
        .anonymiseTaskComments(TENANT, SUBJECT, ErasureService.ANONYMISED_ACTOR);
    verify(subjectRepository).redactAuditEvents(TENANT, SUBJECT);
    verify(sideEffects).evictCaches(TENANT, SUBJECT);
    verify(sideEffects).deleteIndexEntries(TENANT, SUBJECT);
    verify(stepRepository, times(ErasureStep.values().length))
        .record(eq(TENANT), eq(REQUEST_ID), anyString(), anyInt(), eq(NOW));
    verify(requestRepository).markInProgress(TENANT, REQUEST_ID);
    verify(requestRepository).markCompleted(TENANT, REQUEST_ID, NOW);
    verify(evidenceRepository).insert(outcome.evidence());
    ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
    verify(requests)
        .record(
            eq(TENANT),
            eq(REQUEST_ID),
            eq("DATA_SUBJECT_ERASURE_COMPLETED"),
            detail.capture(),
            eq(ACTOR));
    assertThat(detail.getValue()).isEqualTo("steps=10,rows=12");
  }

  @Test
  void refusesExecutionBeforeVerificationAndWithoutAVerifier() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.REQUESTED, null));
    assertThatThrownBy(() -> service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).status().value())
        .isEqualTo(409);

    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.VERIFIED, null));
    assertThatThrownBy(() -> service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("must be verified");
    verify(subjectRepository, never()).deleteUser(any(), any());
  }

  @Test
  void rejectsAnAccessRequest() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(
            new DataSubjectRequest(
                REQUEST_ID,
                TENANT,
                SUBJECT,
                DataSubjectRequestType.ACCESS,
                DataSubjectRequestStatus.VERIFIED,
                ACTOR,
                NOW,
                VERIFIER,
                NOW,
                null,
                null));

    assertThatThrownBy(() -> service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
  }

  @Test
  void treatsAnAlreadyCompletedRequestIdempotently() {
    ErasureEvidence existing =
        new ErasureEvidence(
            UUID.randomUUID(),
            REQUEST_ID,
            TENANT,
            "reference",
            NOW,
            ACTOR,
            Map.of("USER_DELETED", 1),
            1);
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.COMPLETED, VERIFIER));
    when(evidenceRepository.findByRequestId(TENANT, REQUEST_ID)).thenReturn(Optional.of(existing));

    ErasureOutcome outcome = service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID);

    assertThat(outcome.evidence()).isSameAs(existing);
    verify(subjectRepository, never()).deleteUser(any(), any());
    verify(evidenceRepository, never()).insert(any());
    verify(requestRepository, never()).markCompleted(any(), any(), any());
  }

  @Test
  void failsClosedWhenTheCompletedRequestHasNoEvidenceRow() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.COMPLETED, VERIFIER));
    when(evidenceRepository.findByRequestId(TENANT, REQUEST_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void recordsAPartialFailureNamingTheStepAndReturnsNoEvidence() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.VERIFIED, VERIFIER));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(subjectRepository.deleteSsoIdentities(TENANT, SUBJECT))
        .thenThrow(new IllegalStateException("sso delete failed"));

    ErasureOutcome outcome = service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.PARTIAL_FAILURE);
    assertThat(outcome.request().failureReason())
        .isEqualTo("SSO_IDENTITIES_DELETED: sso delete failed");
    assertThat(outcome.evidence()).isNull();
    verify(requestRepository)
        .markPartialFailure(TENANT, REQUEST_ID, "SSO_IDENTITIES_DELETED: sso delete failed");
    verify(requests)
        .record(
            eq(TENANT), eq(REQUEST_ID), eq("DATA_SUBJECT_ERASURE_PARTIAL"), anyString(), eq(ACTOR));
    verify(requestRepository, never()).markCompleted(any(), any(), any());
    verify(evidenceRepository, never()).insert(any());
    verify(subjectRepository, never()).deleteUser(any(), any());
  }

  @Test
  void truncatesALongFailureReason() {
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.VERIFIED, VERIFIER));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(new LinkedHashMap<>());
    when(subjectRepository.anonymiseNotifications(eq(TENANT), eq(SUBJECT), anyString()))
        .thenThrow(new IllegalStateException("x".repeat(600)));

    ErasureOutcome outcome = service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID);

    assertThat(outcome.request().failureReason()).hasSize(500);
    assertThat(outcome.request().failureReason()).startsWith("NOTIFICATIONS_ANONYMISED: ");
  }

  @Test
  void resumesAfterAFailureWithoutDoubleCountingCompletedSteps() {
    Map<String, Integer> completed = new LinkedHashMap<>();
    completed.put(ErasureStep.NOTIFICATIONS_ANONYMISED.name(), 2);
    completed.put(ErasureStep.REFRESH_TOKENS_DELETED.name(), 1);
    when(requests.loadAuthorised(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .thenReturn(request(DataSubjectRequestStatus.PARTIAL_FAILURE, VERIFIER));
    when(stepRepository.completedSteps(TENANT, REQUEST_ID)).thenReturn(completed);

    ErasureOutcome outcome = service.execute(TENANT, TENANT, "TENANT_ADMIN", ACTOR, REQUEST_ID);

    assertThat(outcome.request().status()).isEqualTo(DataSubjectRequestStatus.COMPLETED);
    assertThat(outcome.request().failureReason()).isNull();
    assertThat(outcome.evidence().tableCounts())
        .containsEntry("NOTIFICATIONS_ANONYMISED", 2)
        .containsEntry("REFRESH_TOKENS_DELETED", 1);
    assertThat(outcome.evidence().totalRows()).isEqualTo(2 + 1 + 10);
    verify(subjectRepository, never()).anonymiseNotifications(any(), any(), anyString());
    verify(subjectRepository, never()).deleteRefreshTokens(any(), any());
    verify(stepRepository, times(ErasureStep.values().length - 2))
        .record(eq(TENANT), eq(REQUEST_ID), anyString(), anyInt(), eq(NOW));
  }

  @Test
  void propagatesTheAccessRefusalOfTheRequestService() {
    when(requests.loadAuthorised(TENANT, TENANT, "EMPLOYEE", REQUEST_ID))
        .thenThrow(
            new AwapException(
                ErrorCode.FORBIDDEN,
                org.springframework.http.HttpStatus.FORBIDDEN,
                "Only tenant admins can manage data subject requests."));

    assertThatThrownBy(() -> service.execute(TENANT, TENANT, "EMPLOYEE", ACTOR, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);
    verify(requestRepository, never()).markInProgress(any(), any());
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
        status == DataSubjectRequestStatus.PARTIAL_FAILURE ? "previous failure" : null);
  }
}
