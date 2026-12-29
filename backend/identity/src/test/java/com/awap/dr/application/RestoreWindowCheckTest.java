package com.awap.dr.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.dr.application.RestoreWindowCheck.Decision;
import com.awap.dr.application.RestoreWindowCheck.OverrideRecorder;
import com.awap.dr.application.RestoreWindowCheck.Reason;
import com.awap.dr.application.RestoreWindowCheck.Request;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Restore erasure window decision matrix and UTC parsing (issue 655). */
class RestoreWindowCheckTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant LATEST = Instant.parse("2026-12-20T10:00:00Z");

  private static Request request(
      Instant restore, Instant latest, boolean expected, boolean override) {
    return new Request(
        TENANT,
        restore,
        latest,
        expected,
        override,
        override ? ACTOR : null,
        override ? "DR emergency override" : null);
  }

  @Test
  void allowsARestorePointAfterTheLatestErasureTimestamp() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST.plusSeconds(1), LATEST, false, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reason()).isEqualTo(Reason.ALLOWED_AFTER_ERASURE);
    assertThat(decision.overrideUsed()).isFalse();
  }

  @Test
  void allowsARestoreAtTheExactErasureTimestamp() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST, LATEST, false, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reason()).isEqualTo(Reason.ALLOWED_AFTER_ERASURE);
  }

  @Test
  void allowsARestoreForATenantWithNoErasureRecords() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST, null, false, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reason()).isEqualTo(Reason.ALLOWED_NO_ERASURE_RECORDS);
    assertThat(decision.latestErasureAt()).isNull();
  }

  @Test
  void refusesARestorePointBeforeARecordedErasure() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST.minusSeconds(3600), LATEST, false, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reason()).isEqualTo(Reason.REFUSED_BEFORE_ERASURE);
    assertThat(decision.restoreTimestamp()).isEqualTo(LATEST.minusSeconds(3600));
  }

  @Test
  void refusesARestorePointExactlyOneSecondBeforeTheErasureInstant() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST.minusSeconds(1), LATEST, false, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reason()).isEqualTo(Reason.REFUSED_BEFORE_ERASURE);
  }

  @Test
  void refusesWhenMetadataIsExpectedButMissing() {
    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST, null, true, false), mock(OverrideRecorder.class));

    assertThat(decision.allowed()).isFalse();
    assertThat(decision.reason()).isEqualTo(Reason.REFUSED_MISSING_METADATA);
  }

  @Test
  void overridePathRecordsAnAuditEventAndCreatesAReErasureFollowUp() {
    UUID followUp = UUID.randomUUID();
    OverrideRecorder recorder = mock(OverrideRecorder.class);
    when(recorder.recordOverride(
            TENANT, LATEST.minusSeconds(3600), LATEST, ACTOR, "DR emergency override"))
        .thenReturn(followUp);

    Decision decision =
        RestoreWindowCheck.evaluate(
            request(LATEST.minusSeconds(3600), LATEST, false, true), recorder);

    assertThat(decision.allowed()).isTrue();
    assertThat(decision.reason()).isEqualTo(Reason.OVERRIDE_AUDITED);
    assertThat(decision.overrideUsed()).isTrue();
    assertThat(decision.followUpId()).isEqualTo(followUp);
    verify(recorder)
        .recordOverride(TENANT, LATEST.minusSeconds(3600), LATEST, ACTOR, "DR emergency override");
  }

  @Test
  void failsTheOverrideWhenTheAuditRecordCannotBeWritten() {
    OverrideRecorder failing = mock(OverrideRecorder.class);
    when(failing.recordOverride(
            TENANT, LATEST.minusSeconds(60), LATEST, ACTOR, "DR emergency override"))
        .thenThrow(new IllegalStateException("audit store unavailable"));
    Decision failed =
        RestoreWindowCheck.evaluate(request(LATEST.minusSeconds(60), LATEST, false, true), failing);
    assertThat(failed.allowed()).isFalse();
    assertThat(failed.reason()).isEqualTo(Reason.REFUSED_OVERRIDE_AUDIT_FAILED);

    OverrideRecorder missingFollowUp = mock(OverrideRecorder.class);
    when(missingFollowUp.recordOverride(
            TENANT, LATEST.minusSeconds(60), LATEST, ACTOR, "DR emergency override"))
        .thenReturn(null);
    Decision noFollowUp =
        RestoreWindowCheck.evaluate(
            request(LATEST.minusSeconds(60), LATEST, false, true), missingFollowUp);
    assertThat(noFollowUp.allowed()).isFalse();
    assertThat(noFollowUp.reason()).isEqualTo(Reason.REFUSED_OVERRIDE_AUDIT_FAILED);
  }

  @Test
  void refusesAnOverrideWithoutActorOrReason() {
    OverrideRecorder recorder = mock(OverrideRecorder.class);
    Decision noActor =
        RestoreWindowCheck.evaluate(
            new Request(TENANT, LATEST.minusSeconds(60), LATEST, false, true, null, "reason"),
            recorder);
    Decision noReason =
        RestoreWindowCheck.evaluate(
            new Request(TENANT, LATEST.minusSeconds(60), LATEST, false, true, ACTOR, " "),
            recorder);
    assertThat(noActor.allowed()).isFalse();
    assertThat(noActor.reason()).isEqualTo(Reason.REFUSED_INVALID_OVERRIDE);
    assertThat(noReason.allowed()).isFalse();
    assertThat(noReason.reason()).isEqualTo(Reason.REFUSED_INVALID_OVERRIDE);
    verifyNoInteractions(recorder);
  }

  @Test
  void flagsAnOverrideDecisionWithoutAReErasureFollowUp() {
    assertThatThrownBy(
            () -> new Decision(true, Reason.OVERRIDE_AUDITED, LATEST, LATEST, true, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("re-erasure follow-up");
    assertThatThrownBy(
            () ->
                new Decision(
                    true, Reason.ALLOWED_AFTER_ERASURE, LATEST, LATEST, false, UUID.randomUUID()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("follow-up requires an override");
    assertThatThrownBy(
            () -> new Decision(true, Reason.ALLOWED_NO_ERASURE_RECORDS, null, LATEST, false, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("restoreTimestamp");
  }

  @Test
  void rejectsMissingRestoreTimestampAndNonUtcTimestamps() {
    assertThatThrownBy(
            () ->
                RestoreWindowCheck.evaluate(
                    new Request(TENANT, null, LATEST, false, false, null, null),
                    mock(OverrideRecorder.class)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("restoreTimestamp");

    assertThat(RestoreWindowCheck.parseUtcTimestamp("2026-12-29T10:00:00Z"))
        .isEqualTo(Instant.parse("2026-12-29T10:00:00Z"));
    assertThatThrownBy(() -> RestoreWindowCheck.parseUtcTimestamp("2026-12-29T10:00:00+03:00"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTC");
    assertThatThrownBy(() -> RestoreWindowCheck.parseUtcTimestamp("2026-12-29T10:00:00"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTC");
    assertThatThrownBy(() -> RestoreWindowCheck.parseUtcTimestamp("not-a-timeZ"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTC");
    assertThatThrownBy(() -> RestoreWindowCheck.parseUtcTimestamp(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("UTC");
  }
}
