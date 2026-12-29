package com.awap.dr.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.dr.domain.ErasureWindow;
import com.awap.dr.infrastructure.ErasureWindowRepository;
import com.awap.dr.infrastructure.RestoreOverrideRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Service-level restore window checks and fail-closed metadata (issue 655). */
class ErasureWindowServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant LATEST = Instant.parse("2026-12-20T10:00:00Z");

  private final ErasureWindowRepository repository = mock(ErasureWindowRepository.class);
  private final RestoreOverrideRepository recorder = mock(RestoreOverrideRepository.class);
  private final ErasureWindowService service = new ErasureWindowService(repository, recorder);

  @Test
  void readsTheMinimumRestorePointAndValidatesInputs() {
    when(repository.latestErasureAt(TENANT)).thenReturn(Optional.of(LATEST));
    assertThat(service.minimumRestorePoint(TENANT, "SYSTEM_ADMIN").minimumRestorePoint())
        .isEqualTo(LATEST);
    assertThatThrownBy(() -> service.minimumRestorePoint(TENANT, "TENANT_ADMIN"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> service.minimumRestorePoint(null, "SYSTEM_ADMIN"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void refusesABackupBeforeTheErasureAndFailsClosedWhenMetadataIsMissing() {
    when(repository.latestErasureAt(TENANT))
        .thenReturn(Optional.of(LATEST), Optional.empty(), Optional.empty());
    when(repository.hasPriorErasureRequests(TENANT)).thenReturn(false, false, true);

    RestoreWindowCheck.Decision refused =
        service.check(TENANT, "2026-12-19T10:00:00Z", false, null, null);
    assertThat(refused.allowed()).isFalse();
    assertThat(refused.reason()).isEqualTo(RestoreWindowCheck.Reason.REFUSED_BEFORE_ERASURE);

    RestoreWindowCheck.Decision allowed =
        service.check(TENANT, "2026-12-01T10:00:00Z", false, null, null);
    assertThat(allowed.reason()).isEqualTo(RestoreWindowCheck.Reason.ALLOWED_NO_ERASURE_RECORDS);

    RestoreWindowCheck.Decision missing =
        service.check(TENANT, "2026-12-01T10:00:00Z", false, null, null);
    assertThat(missing.reason()).isEqualTo(RestoreWindowCheck.Reason.REFUSED_MISSING_METADATA);
  }

  @Test
  void auditedOverrideCreatesTheReErasureFollowUpAndInvalidInputsAreRejected() {
    when(repository.latestErasureAt(TENANT)).thenReturn(Optional.of(LATEST));
    UUID followUp = UUID.randomUUID();
    when(recorder.recordOverride(
            TENANT, Instant.parse("2026-12-19T10:00:00Z"), LATEST, ACTOR, "DR"))
        .thenReturn(followUp);

    RestoreWindowCheck.Decision audited =
        service.check(TENANT, "2026-12-19T10:00:00Z", true, ACTOR, "DR");
    assertThat(audited.allowed()).isTrue();
    assertThat(audited.reason()).isEqualTo(RestoreWindowCheck.Reason.OVERRIDE_AUDITED);
    assertThat(audited.followUpId()).isEqualTo(followUp);

    RestoreWindowCheck.Decision invalidOverride =
        service.check(TENANT, "2026-12-19T10:00:00Z", true, null, null);
    assertThat(invalidOverride.reason())
        .isEqualTo(RestoreWindowCheck.Reason.REFUSED_INVALID_OVERRIDE);

    assertThatThrownBy(() -> service.check(TENANT, "2026-12-19T10:00:00+03:00", false, null, null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.check(null, "2026-12-19T10:00:00Z", false, null, null))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void recordOverrideFailureIsRefusedFailClosed() {
    when(repository.latestErasureAt(TENANT)).thenReturn(Optional.of(LATEST));
    when(recorder.recordOverride(
            TENANT, Instant.parse("2026-12-19T10:00:00Z"), LATEST, ACTOR, "DR"))
        .thenThrow(new IllegalStateException("audit unavailable"));

    RestoreWindowCheck.Decision failed =
        service.check(TENANT, "2026-12-19T10:00:00Z", true, ACTOR, "DR");

    assertThat(failed.allowed()).isFalse();
    assertThat(failed.reason()).isEqualTo(RestoreWindowCheck.Reason.REFUSED_OVERRIDE_AUDIT_FAILED);
  }

  @Test
  void windowRecordCarriesTheTenantAndWatermark() {
    ErasureWindow window = new ErasureWindow(TENANT, LATEST);
    assertThat(window.tenantId()).isEqualTo(TENANT);
    assertThat(window.minimumRestorePoint()).isEqualTo(LATEST);
  }
}
