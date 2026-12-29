package com.awap.dr.application;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

/**
 * Pure decision logic for the restore erasure window (issue 655).
 *
 * <p>A restore point before the latest completed erasure is refused unless an audited override is
 * supplied. Missing erasure metadata blocks the restore fail-closed when the tenant has prior
 * erasure requests. An override records an audit event and creates a mandatory re-erasure
 * follow-up; an override without a follow-up or whose audit write fails is refused.
 */
public final class RestoreWindowCheck {

  private RestoreWindowCheck() {}

  /** Why a restore decision was allowed or refused. */
  public enum Reason {
    ALLOWED_AFTER_ERASURE,
    ALLOWED_NO_ERASURE_RECORDS,
    OVERRIDE_AUDITED,
    REFUSED_BEFORE_ERASURE,
    REFUSED_MISSING_METADATA,
    REFUSED_INVALID_OVERRIDE,
    REFUSED_OVERRIDE_AUDIT_FAILED
  }

  /** Restore window request with UTC restore target and optional override details. */
  public record Request(
      UUID tenantId,
      Instant restoreTimestamp,
      Instant latestErasureAt,
      boolean metadataExpected,
      boolean overrideRequested,
      UUID actorId,
      String overrideReason) {}

  /** Restore window decision; an audited override always carries its re-erasure follow-up. */
  public record Decision(
      boolean allowed,
      Reason reason,
      Instant restoreTimestamp,
      Instant latestErasureAt,
      boolean overrideUsed,
      UUID followUpId) {

    public Decision {
      if (restoreTimestamp == null) {
        throw new IllegalArgumentException("restoreTimestamp is required.");
      }
      if (overrideUsed && followUpId == null) {
        throw new IllegalArgumentException(
            "An override requires a re-erasure follow-up to be recorded.");
      }
      if (!overrideUsed && followUpId != null) {
        throw new IllegalArgumentException("A follow-up requires an override decision.");
      }
    }
  }

  /** Writes the audit record and creates the re-erasure follow-up, returning its id. */
  @FunctionalInterface
  public interface OverrideRecorder {

    UUID recordOverride(
        UUID tenantId,
        Instant restoreTimestamp,
        Instant latestErasureAt,
        UUID actorId,
        String reason);
  }

  /** Parses a strict UTC ISO-8601 instant ending in Z; any offset is rejected. */
  public static Instant parseUtcTimestamp(String value) {
    if (value == null || !value.endsWith("Z")) {
      throw new IllegalArgumentException("timestamp must be a UTC ISO-8601 instant ending in Z.");
    }
    try {
      return Instant.parse(value);
    } catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException(
          "timestamp must be a UTC ISO-8601 instant ending in Z.", invalid);
    }
  }

  /** Evaluates the restore target against the erasure window. */
  public static Decision evaluate(Request request, OverrideRecorder recorder) {
    if (request.restoreTimestamp() == null) {
      throw new IllegalArgumentException("restoreTimestamp is required.");
    }
    Instant restore = request.restoreTimestamp();
    Instant latest = request.latestErasureAt();
    if (latest == null) {
      if (request.metadataExpected()) {
        return new Decision(false, Reason.REFUSED_MISSING_METADATA, restore, null, false, null);
      }
      return new Decision(true, Reason.ALLOWED_NO_ERASURE_RECORDS, restore, null, false, null);
    }
    if (!restore.isBefore(latest)) {
      return new Decision(true, Reason.ALLOWED_AFTER_ERASURE, restore, latest, false, null);
    }
    if (!request.overrideRequested()) {
      return new Decision(false, Reason.REFUSED_BEFORE_ERASURE, restore, latest, false, null);
    }
    if (request.actorId() == null
        || request.overrideReason() == null
        || request.overrideReason().isBlank()) {
      return new Decision(false, Reason.REFUSED_INVALID_OVERRIDE, restore, latest, false, null);
    }
    UUID followUpId;
    try {
      followUpId =
          recorder.recordOverride(
              request.tenantId(), restore, latest, request.actorId(), request.overrideReason());
    } catch (RuntimeException auditFailure) {
      return new Decision(
          false, Reason.REFUSED_OVERRIDE_AUDIT_FAILED, restore, latest, false, null);
    }
    if (followUpId == null) {
      return new Decision(
          false, Reason.REFUSED_OVERRIDE_AUDIT_FAILED, restore, latest, false, null);
    }
    return new Decision(true, Reason.OVERRIDE_AUDITED, restore, latest, true, followUpId);
  }
}
