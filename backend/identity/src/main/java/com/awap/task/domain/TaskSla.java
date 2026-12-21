package com.awap.task.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.time.Instant;

/**
 * Task-level SLA rules (issue 625).
 *
 * <p>The bounds and UTC semantics match the APPROVAL SLA: an optional {@code taskSlaMinutes}
 * integer between 1 and 10080 minutes (one week), converted to a deadline instant from the start
 * instant. Precedence: when both an approval SLA deadline and a task SLA apply to one task, the
 * approval SLA wins, so a task created by an APPROVAL/AI node keeps its {@code approvalSlaMinutes}
 * deadline and never a second source. A manual escalate restarts a fixed one-hour window.
 */
public final class TaskSla {

  /** Field name on a TASK node config and the task creation input. */
  public static final String FIELD = "taskSlaMinutes";

  public static final int MIN_MINUTES = 1;

  public static final int MAX_MINUTES = 10_080;

  /** Manual escalation through the escalate endpoint restarts a one-hour window. */
  public static final int MANUAL_WINDOW_MINUTES = 60;

  private TaskSla() {}

  /**
   * Validates an optional minutes value.
   *
   * @return {@code null} when the value is absent or valid, otherwise the reason it is invalid
   */
  public static String validate(Integer minutes) {
    if (minutes == null) {
      return null;
    }
    return inRange(BigInteger.valueOf(minutes)) ? null : rangeError();
  }

  /**
   * Validates the optional {@code taskSlaMinutes} field of a node config. Absent or null is valid;
   * a non-integer, zero, negative or over-limit value is rejected.
   */
  public static String validateConfig(JsonNode config) {
    if (config == null || !config.isObject()) {
      return null;
    }
    JsonNode node = config.get(FIELD);
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isIntegralNumber()) {
      return "must be an integer number of minutes";
    }
    return inRange(node.bigIntegerValue()) ? null : rangeError();
  }

  /** Reads the validated node config value; missing or invalid yields {@code null}. */
  public static Integer fromConfig(JsonNode config) {
    if (validateConfig(config) != null) {
      return null;
    }
    JsonNode node = config.get(FIELD);
    return node == null || node.isNull() ? null : node.intValue();
  }

  /** UTC deadline for a task created at {@code startUtc} with the given target. */
  public static Instant deadlineFrom(Instant startUtc, int minutes) {
    return startUtc.plusSeconds(minutes * 60L);
  }

  /**
   * Resolves the effective deadline. An approval deadline wins over a task SLA; a task SLA becomes
   * {@link TaskSlaSource#TASK}; without either the task has no SLA.
   */
  public static Resolution resolve(
      Integer taskSlaMinutes,
      Instant approvalDeadline,
      Integer approvalTargetMinutes,
      Instant now) {
    if (approvalDeadline != null) {
      return new Resolution(approvalDeadline, TaskSlaSource.APPROVAL, approvalTargetMinutes);
    }
    if (taskSlaMinutes != null) {
      return new Resolution(deadlineFrom(now, taskSlaMinutes), TaskSlaSource.TASK, taskSlaMinutes);
    }
    return Resolution.NONE;
  }

  private static boolean inRange(BigInteger minutes) {
    return minutes.compareTo(BigInteger.valueOf(MIN_MINUTES)) >= 0
        && minutes.compareTo(BigInteger.valueOf(MAX_MINUTES)) <= 0;
  }

  private static String rangeError() {
    return "must be between " + MIN_MINUTES + " and " + MAX_MINUTES + " minutes";
  }

  /** The resolved SLA of a task: deadline, auditable source and configured target minutes. */
  public record Resolution(Instant escalateAt, TaskSlaSource source, Integer targetMinutes) {

    public static final Resolution NONE = new Resolution(null, null, null);
  }
}
