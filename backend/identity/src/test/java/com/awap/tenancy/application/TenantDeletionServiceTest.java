package com.awap.tenancy.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.TenantDeletionState;
import com.awap.tenancy.application.TenantDeletionService.DeletionRequestCreated;
import com.awap.tenancy.application.TenantDeletionService.TenantDeletionStatusView;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionEvidenceRepository;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TenantDeletionServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID REQUEST = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-20T10:00:00Z");
  private static final String TOKEN = "token-value";

  private final TenantDeletionRepository repository = mock(TenantDeletionRepository.class);
  private final TenantDeletionEvidenceRepository evidence =
      mock(TenantDeletionEvidenceRepository.class);
  private final TenantPurgeWorker worker = mock(TenantPurgeWorker.class);
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

  private TenantDeletionService service;

  @BeforeEach
  void setUp() {
    service = new TenantDeletionService(repository, evidence, worker, clock, 24);
  }

  @Test
  void opensAPendingRequestWithACoolingOffWindowAndStoresOnlyTheTokenDigest() {
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.ACTIVE));

    DeletionRequestCreated created = service.requestDeletion("SYSTEM_ADMIN", ADMIN, TENANT);

    assertThat(created.request().status()).isEqualTo(TenantDeletionStatus.PENDING);
    assertThat(created.request().requestedBy()).isEqualTo(ADMIN);
    assertThat(created.request().requestedAt()).isEqualTo(NOW);
    assertThat(created.request().executeAfter()).isEqualTo(NOW.plus(Duration.ofHours(24)));
    assertThat(created.confirmationToken()).isNotBlank();
    ArgumentCaptor<String> digest = ArgumentCaptor.forClass(String.class);
    verify(repository)
        .insertRequest(
            any(TenantDeletionRequest.class),
            digest.capture(),
            eq(created.request().executeAfter()));
    assertThat(digest.getValue()).isNotEqualTo(created.confirmationToken());
    assertThat(digest.getValue()).hasSize(36);
    verify(repository).markTenantPendingDeletion(TENANT, NOW, NOW.plus(Duration.ofHours(24)));
  }

  @Test
  void onlyAPlatformAdministratorCanRequestOrReadAStatus() {
    for (String role : new String[] {"TENANT_ADMIN", "EMPLOYEE", null}) {
      assertThatThrownBy(() -> service.requestDeletion(role, ADMIN, TENANT))
          .isInstanceOf(AwapException.class)
          .satisfies(
              error ->
                  assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
      assertThatThrownBy(() -> service.status(role, TENANT))
          .isInstanceOf(AwapException.class)
          .satisfies(
              error ->
                  assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
    }
    verifyNoInteractions(repository, worker);
  }

  @Test
  void refusesAnUnknownTenantOrOneThatIsAlreadyPendingOrDeleted() {
    when(repository.findState(TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.requestDeletion("SYSTEM_ADMIN", ADMIN, TENANT))
        .hasMessageContaining("not found");
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    assertThatThrownBy(() -> service.requestDeletion("SYSTEM_ADMIN", ADMIN, TENANT))
        .isInstanceOf(AwapException.class)
        .satisfies(error -> assertThat(((AwapException) error).status().value()).isEqualTo(409));
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.DELETED));
    assertThatThrownBy(() -> service.requestDeletion("SYSTEM_ADMIN", ADMIN, TENANT))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void confirmRunsThePurgeOnceTheWindowElapsedAndTheTokenMatches() {
    TenantDeletionRequest request =
        request(TenantDeletionStatus.PENDING, NOW.minusSeconds(3600), null);
    TenantPurgeOutcome outcome =
        new TenantPurgeOutcome(
            request(TenantDeletionStatus.COMPLETED, request.executeAfter(), NOW), evidence());
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(repository.findTokenDigest(request.id()))
        .thenReturn(Optional.of(TenantDeletionService.digest(TOKEN)));
    when(worker.purge(request.id())).thenReturn(outcome);

    TenantPurgeOutcome result = service.confirmDeletion("SYSTEM_ADMIN", TENANT, TOKEN);

    assertThat(result).isSameAs(outcome);
    verify(repository).markReady(request.id());
    verify(worker).purge(request.id());
  }

  @Test
  void confirmRefusesBeforeTheCoolingOffWindowElapsed() {
    TenantDeletionRequest request =
        request(TenantDeletionStatus.PENDING, NOW.plusSeconds(60), null);
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(repository.findTokenDigest(request.id()))
        .thenReturn(Optional.of(TenantDeletionService.digest(TOKEN)));

    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, TOKEN))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("cooling-off");

    verify(worker, never()).purge(any());
    verify(repository, never()).markReady(any());
  }

  @Test
  void confirmRejectsAMissingOrWrongToken() {
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, null))
        .hasMessageContaining("token");
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, "  "))
        .hasMessageContaining("token");
    verify(repository, never()).findLatestRequest(any());

    TenantDeletionRequest request =
        request(TenantDeletionStatus.PENDING, NOW.minusSeconds(60), null);
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(repository.findTokenDigest(request.id()))
        .thenReturn(Optional.of(TenantDeletionService.digest(TOKEN)));
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, "other"))
        .hasMessageContaining("does not match");
    verify(worker, never()).purge(any());
  }

  @Test
  void confirmNeedsATenantAndAnExistingRequest() {
    when(repository.findState(OTHER_TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", OTHER_TENANT, TOKEN))
        .hasMessageContaining("not found");
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.ACTIVE));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, TOKEN))
        .hasMessageContaining("No tenant deletion request");
    assertThatThrownBy(() -> service.confirmDeletion("TENANT_ADMIN", TENANT, TOKEN))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));
  }

  @Test
  void confirmingACompletedRequestReturnsTheStoredEvidenceWithoutRunningAgain() {
    TenantDeletionRequest request =
        request(TenantDeletionStatus.COMPLETED, NOW.minusSeconds(7200), NOW);
    TenantDeletionEvidence row = evidence();
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.DELETED));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(evidence.findByRequestId(request.id())).thenReturn(Optional.of(row));

    TenantPurgeOutcome outcome = service.confirmDeletion("SYSTEM_ADMIN", TENANT, TOKEN);

    assertThat(outcome.evidence()).isEqualTo(row);
    verify(worker, never()).purge(any());
    verify(repository, never()).markReady(any());
  }

  @Test
  void confirmingACompletedRequestWithoutEvidenceAnswersNotFound() {
    TenantDeletionRequest request =
        request(TenantDeletionStatus.COMPLETED, NOW.minusSeconds(7200), NOW);
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.DELETED));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(evidence.findByRequestId(request.id())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.confirmDeletion("SYSTEM_ADMIN", TENANT, TOKEN))
        .hasMessageContaining("evidence");
    verify(worker, never()).purge(any());
  }

  @Test
  void statusReportsTheStateTheLatestRequestAndTheEvidence() {
    TenantDeletionRequest request =
        request(TenantDeletionStatus.COMPLETED, NOW.minusSeconds(7200), NOW);
    TenantDeletionEvidence row = evidence();
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.DELETED));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(request));
    when(evidence.findByRequestId(request.id())).thenReturn(Optional.of(row));

    TenantDeletionStatusView view = service.status("SYSTEM_ADMIN", TENANT);

    assertThat(view.state()).isEqualTo(TenantDeletionState.DELETED);
    assertThat(view.request()).isEqualTo(request);
    assertThat(view.evidence()).isEqualTo(row);

    when(repository.findLatestRequest(OTHER_TENANT)).thenReturn(Optional.empty());
    when(repository.findState(OTHER_TENANT)).thenReturn(Optional.of(TenantDeletionState.ACTIVE));
    TenantDeletionStatusView active = service.status("SYSTEM_ADMIN", OTHER_TENANT);
    assertThat(active.request()).isNull();
    assertThat(active.evidence()).isNull();
  }

  @Test
  void statusRefusesAnUnknownTenant() {
    when(repository.findState(TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.status("SYSTEM_ADMIN", TENANT))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not found");
  }

  @Test
  void digestIsStableAndNeverTheToken() {
    assertThat(TenantDeletionService.digest(TOKEN)).isEqualTo(TenantDeletionService.digest(TOKEN));
    assertThat(TenantDeletionService.digest(TOKEN))
        .isNotEqualTo(TenantDeletionService.digest("other"));
  }

  private static TenantDeletionRequest request(
      TenantDeletionStatus status, Instant executeAfter, Instant completedAt) {
    return new TenantDeletionRequest(
        REQUEST, TENANT, ADMIN, NOW.minusSeconds(7200), executeAfter, status, completedAt, null);
  }

  private static TenantDeletionEvidence evidence() {
    return new TenantDeletionEvidence(
        UUID.randomUUID(),
        REQUEST,
        TENANT,
        NOW,
        ADMIN,
        Map.of("SESSIONS_REVOKED", 2),
        Map.of("versions", 3),
        2,
        3);
  }
}
