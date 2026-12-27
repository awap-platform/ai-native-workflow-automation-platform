package com.awap.privacy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DataSubjectRequestServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final UUID SUBJECT = UUID.randomUUID();
  private static final UUID REQUEST_ID = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");

  private final DataSubjectRequestRepository repository = mock(DataSubjectRequestRepository.class);
  private final OrganizationAuditEventRepository auditRepository =
      mock(OrganizationAuditEventRepository.class);
  private final DataSubjectRequestService service =
      new DataSubjectRequestService(repository, auditRepository, Clock.fixed(NOW, ZoneOffset.UTC));

  @Test
  void createsARequestedErasureRequestForATenantAdmin() {
    when(repository.subjectExists(TENANT, SUBJECT)).thenReturn(true);

    DataSubjectRequest created =
        service.create(
            TENANT, TENANT, "TENANT_ADMIN", ACTOR, SUBJECT, DataSubjectRequestType.ERASURE);

    assertThat(created.status()).isEqualTo(DataSubjectRequestStatus.REQUESTED);
    assertThat(created.requestedAt()).isEqualTo(NOW);
    assertThat(created.verifiedBy()).isNull();
    assertThat(created.id()).isNotNull();
    verify(repository).insert(created);
    ArgumentCaptor<OrganizationAuditEvent> audit =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(auditRepository).save(audit.capture());
    assertThat(audit.getValue().getAction()).isEqualTo("DATA_SUBJECT_REQUEST_CREATED");
    assertThat(audit.getValue().getNewValue()).isEqualTo("ERASURE");
    assertThat(audit.getValue().getActorId()).isEqualTo(ACTOR);
  }

  @Test
  void rejectsANonAdminCallerAndAForeignTenant() {
    assertThatThrownBy(
            () ->
                service.create(
                    TENANT, TENANT, "EMPLOYEE", ACTOR, SUBJECT, DataSubjectRequestType.ERASURE))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    assertThatThrownBy(
            () ->
                service.create(
                    OTHER_TENANT,
                    TENANT,
                    "TENANT_ADMIN",
                    ACTOR,
                    SUBJECT,
                    DataSubjectRequestType.ERASURE))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);
    verify(repository, never()).insert(any());
  }

  @Test
  void validatesTheSubjectTypeAndExistence() {
    assertThatThrownBy(() -> service.create(TENANT, TENANT, "TENANT_ADMIN", ACTOR, null, null))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);

    when(repository.subjectExists(TENANT, SUBJECT)).thenReturn(false);
    assertThatThrownBy(
            () ->
                service.create(
                    TENANT, TENANT, "TENANT_ADMIN", ACTOR, SUBJECT, DataSubjectRequestType.ERASURE))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
  }

  @Test
  void aSystemAdminMayCreateARequestForAnotherTenant() {
    when(repository.subjectExists(OTHER_TENANT, SUBJECT)).thenReturn(true);

    DataSubjectRequest created =
        service.create(
            OTHER_TENANT, TENANT, "SYSTEM_ADMIN", ACTOR, SUBJECT, DataSubjectRequestType.ACCESS);

    assertThat(created.tenantId()).isEqualTo(OTHER_TENANT);
    assertThat(created.type()).isEqualTo(DataSubjectRequestType.ACCESS);
  }

  @Test
  void verifiesARequestedRequestAndRecordsTheVerifier() {
    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.REQUESTED, null)));
    UUID verifier = UUID.randomUUID();

    DataSubjectRequest verified =
        service.verify(TENANT, TENANT, "TENANT_ADMIN", verifier, REQUEST_ID);

    assertThat(verified.status()).isEqualTo(DataSubjectRequestStatus.VERIFIED);
    assertThat(verified.verifiedBy()).isEqualTo(verifier);
    assertThat(verified.verifiedAt()).isEqualTo(NOW);
    verify(repository).markVerified(TENANT, REQUEST_ID, verifier, NOW);
    ArgumentCaptor<OrganizationAuditEvent> audit =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(auditRepository).save(audit.capture());
    assertThat(audit.getValue().getAction()).isEqualTo("DATA_SUBJECT_REQUEST_VERIFIED");
  }

  @Test
  void rejectsABlankVerifierASelfVerificationAndAnAlreadyVerifiedRequest() {
    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.REQUESTED, null)));

    assertThatThrownBy(() -> service.verify(TENANT, TENANT, "TENANT_ADMIN", null, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).status().value())
        .isEqualTo(400);

    assertThatThrownBy(() -> service.verify(TENANT, TENANT, "TENANT_ADMIN", SUBJECT, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("cannot verify their own request");

    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.VERIFIED, UUID.randomUUID())));
    assertThatThrownBy(
            () -> service.verify(TENANT, TENANT, "TENANT_ADMIN", UUID.randomUUID(), REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).status().value())
        .isEqualTo(409);
    verify(repository, never()).markVerified(any(), any(), any(), any());
  }

  @Test
  void readsARequestAndFailsClosedForUnknownIdsAndMissingRequestId() {
    when(repository.findById(TENANT, REQUEST_ID))
        .thenReturn(Optional.of(request(DataSubjectRequestStatus.VERIFIED, UUID.randomUUID())));
    assertThat(service.get(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID).status())
        .isEqualTo(DataSubjectRequestStatus.VERIFIED);

    when(repository.findById(TENANT, REQUEST_ID)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.get(TENANT, TENANT, "TENANT_ADMIN", REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);

    assertThatThrownBy(() -> service.get(TENANT, TENANT, "TENANT_ADMIN", null))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);

    assertThatThrownBy(() -> service.get(TENANT, TENANT, null, REQUEST_ID))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);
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
        null,
        null);
  }
}
