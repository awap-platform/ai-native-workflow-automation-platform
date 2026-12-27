package com.awap.tenancy.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.TenantDeletionState;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.tenancy.application.TenantDeletionService;
import com.awap.tenancy.application.TenantPurgeOutcome;
import com.awap.tenancy.application.TenantPurgeWorker;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionEvidenceRepository;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import com.awap.tenancy.interfaces.api.TenantDeletionController.ConfirmRequest;
import com.awap.tenancy.interfaces.api.TenantDeletionController.DeletionCreatedResponse;
import com.awap.tenancy.interfaces.api.TenantDeletionController.DeletionOutcomeResponse;
import com.awap.tenancy.interfaces.api.TenantDeletionController.DeletionStatusResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TenantDeletionControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();
  private static final UUID REQUEST = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");

  private final TenantDeletionRepository repository = mock(TenantDeletionRepository.class);
  private final TenantDeletionEvidenceRepository evidence =
      mock(TenantDeletionEvidenceRepository.class);
  private final TenantPurgeWorker worker = mock(TenantPurgeWorker.class);
  private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
  private final TenantDeletionService service =
      new TenantDeletionService(repository, evidence, worker, clock, 24);
  private final TenantDeletionController controller = new TenantDeletionController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(UUID.randomUUID(), ADMIN, "SYSTEM_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void requestCreatesAResponseWithTheOneTimeToken() {
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.ACTIVE));

    DeletionCreatedResponse response = controller.request(TENANT);

    assertThat(response.request().tenantId()).isEqualTo(TENANT);
    assertThat(response.request().status()).isEqualTo("PENDING");
    assertThat(response.request().requestedAt()).isEqualTo(NOW);
    assertThat(response.request().executeAfter()).isEqualTo(NOW.plusSeconds(86_400));
    assertThat(response.confirmationToken()).isNotBlank();
    assertThat(response.request().completedAt()).isNull();
    assertThat(response.request().failureReason()).isNull();
  }

  @Test
  void confirmReturnsTheCompletedOutcomeWithItsEvidence() {
    TenantDeletionRequest pending =
        new TenantDeletionRequest(
            REQUEST,
            TENANT,
            ADMIN,
            NOW.minusSeconds(90_000),
            NOW.minusSeconds(3_600),
            TenantDeletionStatus.PENDING,
            null,
            null);
    TenantDeletionEvidence row =
        new TenantDeletionEvidence(
            UUID.randomUUID(),
            REQUEST,
            TENANT,
            NOW,
            ADMIN,
            Map.of("SESSIONS_REVOKED", 4),
            Map.of("versions", 2),
            4,
            2);
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(pending));
    when(repository.findTokenDigest(REQUEST))
        .thenReturn(Optional.of(TenantDeletionService.digest("secret-token")));
    when(worker.purge(REQUEST))
        .thenReturn(
            new TenantPurgeOutcome(
                new TenantDeletionRequest(
                    REQUEST,
                    TENANT,
                    ADMIN,
                    pending.requestedAt(),
                    pending.executeAfter(),
                    TenantDeletionStatus.COMPLETED,
                    NOW,
                    null),
                row));

    DeletionOutcomeResponse response =
        controller.confirm(TENANT, new ConfirmRequest("secret-token")).getBody();

    assertThat(response).isNotNull();
    assertThat(response.request().status()).isEqualTo("COMPLETED");
    assertThat(response.request().completedAt()).isEqualTo(NOW);
    assertThat(response.evidence().deletedAt()).isEqualTo(NOW);
    assertThat(response.evidence().actorId()).isEqualTo(ADMIN);
    assertThat(response.evidence().tableCounts()).containsEntry("SESSIONS_REVOKED", 4);
    assertThat(response.evidence().objectCounts()).containsEntry("versions", 2);
    assertThat(response.evidence().totalRows()).isEqualTo(4);
    assertThat(response.evidence().totalObjects()).isEqualTo(2);
  }

  @Test
  void confirmWithoutEvidenceOrAnActiveRequestShowsNoEvidence() {
    TenantDeletionRequest pending =
        new TenantDeletionRequest(
            REQUEST,
            TENANT,
            ADMIN,
            NOW,
            NOW.minusSeconds(60),
            TenantDeletionStatus.PENDING,
            null,
            null);
    when(repository.findState(TENANT))
        .thenReturn(Optional.of(TenantDeletionState.PENDING_DELETION));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(pending));
    when(repository.findTokenDigest(REQUEST))
        .thenReturn(Optional.of(TenantDeletionService.digest("secret-token")));
    when(worker.purge(REQUEST)).thenReturn(new TenantPurgeOutcome(pending, null));

    DeletionOutcomeResponse response =
        controller.confirm(TENANT, new ConfirmRequest("secret-token")).getBody();

    assertThat(response.evidence()).isNull();
  }

  @Test
  void statusReportsTheEvidenceWhenThereIsOneAndNoRequestForAnActiveTenant() {
    TenantDeletionRequest completed =
        new TenantDeletionRequest(
            REQUEST,
            TENANT,
            ADMIN,
            NOW.minusSeconds(90_000),
            NOW.minusSeconds(3_600),
            TenantDeletionStatus.COMPLETED,
            NOW,
            null);
    TenantDeletionEvidence row =
        new TenantDeletionEvidence(
            UUID.randomUUID(), REQUEST, TENANT, NOW, ADMIN, Map.of("TABLES", 3), Map.of(), 3, 0);
    when(repository.findState(TENANT)).thenReturn(Optional.of(TenantDeletionState.DELETED));
    when(repository.findLatestRequest(TENANT)).thenReturn(Optional.of(completed));
    when(evidence.findByRequestId(REQUEST)).thenReturn(Optional.of(row));

    DeletionStatusResponse response = controller.status(TENANT).getBody();

    assertThat(response).isNotNull();
    assertThat(response.state()).isEqualTo("DELETED");
    assertThat(response.request().status()).isEqualTo("COMPLETED");
    assertThat(response.evidence().totalRows()).isEqualTo(3);

    UUID active = UUID.randomUUID();
    when(repository.findState(active)).thenReturn(Optional.of(TenantDeletionState.ACTIVE));
    when(repository.findLatestRequest(active)).thenReturn(Optional.empty());
    DeletionStatusResponse none = controller.status(active).getBody();
    assertThat(none.request()).isNull();
    assertThat(none.evidence()).isNull();
  }

  @Test
  void onlyAPlatformAdministratorAndAnAuthenticatedCallerPass() {
    TenantContext.set(UUID.randomUUID(), ADMIN, "TENANT_ADMIN");
    assertThatThrownBy(() -> controller.request(TENANT))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));

    TenantContext.clear();
    assertThatThrownBy(() -> controller.request(TENANT))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.UNAUTHORIZED));
  }

  @Test
  void anUnknownTenantIdAnswersWithNotFound() {
    when(repository.findState(any())).thenReturn(Optional.empty());
    assertThatThrownBy(() -> controller.request(TENANT)).hasMessageContaining("not found");
    assertThatThrownBy(() -> controller.status(TENANT)).hasMessageContaining("not found");
    assertThatThrownBy(() -> controller.confirm(TENANT, new ConfirmRequest("token")))
        .hasMessageContaining("not found");
  }
}
