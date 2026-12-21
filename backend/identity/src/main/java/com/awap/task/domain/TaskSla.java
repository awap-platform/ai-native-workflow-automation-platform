package com.awap.task.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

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

  /** Optional reminder offset list on TASK/APPROVAL node configs and task creation input. */
  public static final String REMINDER_FIELD = "reminderOffsetsMinutes";

  public static final int MAX_REMINDER_OFFSETS = 5;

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

  /**
   * Validates optional reminder offsets. Each offset is minutes before the deadline, strictly
   * ascending, positive, shorter than the target and at most five entries; offsets require an SLA
   * target so a reminder can never exist without a deadline.
   */
  public static String validateReminderOffsets(Integer targetMinutes, List<Integer> offsets) {
    if (offsets == null || offsets.isEmpty()) {
      return null;
    }
    if (targetMinutes == null) {
      return "reminder offsets require an SLA target";
    }
    if (offsets.size() > MAX_REMINDER_OFFSETS) {
      return "at most " + MAX_REMINDER_OFFSETS + " reminder offsets are allowed";
    }
    int previous = 0;
    for (Integer offset : offsets) {
      if (offset == null || offset <= 0) {
        return "reminder offsets must be positive";
      }
      if (offset >= targetMinutes) {
        return "reminder offsets must be shorter than the SLA target";
      }
      if (offset <= previous) {
        return "reminder offsets must be in ascending order without duplicates";
      }
      previous = offset;
    }
    return null;
  }

  /**
   * Validates the optional {@code reminderOffsetsMinutes} array of a node config, resolving the SLA
   * target the same way the engine reads it (task SLA for TASK nodes, approval SLA with the
   * one-hour default and one-week bound for approval nodes).
   */
  public static String validateReminderOffsetsConfig(String nodeType, JsonNode config) {
    if (config == null || !config.isObject()) {
      return null;
    }
    JsonNode node = config.get(REMINDER_FIELD);
    if (node == null || node.isNull()) {
      return null;
    }
    if (!node.isArray()) {
      return "must be an array of integer minutes";
    }
    if (node.size() > MAX_REMINDER_OFFSETS) {
      return "at most " + MAX_REMINDER_OFFSETS + " reminder offsets are allowed";
    }
    List<Integer> offsets = new ArrayList<>();
    for (JsonNode entry : node) {
      if (!entry.isIntegralNumber()) {
        return "must be an array of integer minutes";
      }
      BigInteger raw = entry.bigIntegerValue();
      if (raw.signum() <= 0) {
        return "reminder offsets must be positive";
      }
      if (raw.compareTo(BigInteger.valueOf(MAX_MINUTES)) > 0) {
        return "reminder offsets must be shorter than the SLA target";
      }
      offsets.add(raw.intValue());
    }
    return validateReminderOffsets(reminderTargetMinutes(nodeType, config), offsets);
  }

  /** Reads the validated reminder offsets of a node config; absent or invalid yields none. */
  public static List<Integer> reminderOffsetsFromConfig(JsonNode config) {
    if (config == null || !config.isObject()) {
      return List.of();
    }
    JsonNode node = config.get(REMINDER_FIELD);
    if (node == null || !node.isArray()) {
      return List.of();
    }
    List<Integer> offsets = new ArrayList<>();
    for (JsonNode entry : node) {
      if (!entry.isIntegralNumber()) {
        return List.of();
      }
      offsets.add(entry.intValue());
    }
    return List.copyOf(offsets);
  }

  /** Sorts and serialises reminder offsets for the task column; empty list yields {@code null}. */
  public static String offsetsCsv(List<Integer> offsets) {
    if (offsets == null || offsets.isEmpty()) {
      return null;
    }
    List<Integer> sorted = offsets.stream().sorted().toList();
    return sorted.stream().map(String::valueOf).collect(Collectors.joining(","));
  }

  /** Parses the CSV column form; null and blank yield an empty list. */
  public static List<Integer> parseOffsetsCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    List<Integer> offsets = new ArrayList<>();
    for (String part : csv.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        offsets.add(Integer.parseInt(trimmed));
      }
    }
    return List.copyOf(offsets);
  }

  /**
   * Reminder instants in ascending time order: the largest offset (earliest warning) comes first.
   */
  public static List<Instant> reminderInstants(Instant deadline, List<Integer> offsets) {
    if (deadline == null || offsets == null || offsets.isEmpty()) {
      return List.of();
    }
    return offsets.stream()
        .sorted(Comparator.reverseOrder())
        .map(offset -> deadline.minusSeconds(offset * 60L))
        .toList();
  }

  /** The earliest unsent reminder instant, or {@code null} when every configured offset fired. */
  public static Instant nextReminderInstant(
      Instant deadline, List<Integer> offsets, Set<Integer> alreadySent) {
    if (deadline == null || offsets == null || offsets.isEmpty()) {
      return null;
    }
    Set<Integer> sent = alreadySent == null ? Set.of() : alreadySent;
    for (Integer offset : offsets.stream().sorted(Comparator.reverseOrder()).toList()) {
      if (!sent.contains(offset)) {
        return deadline.minusSeconds(offset * 60L);
      }
    }
    return null;
  }

  /**
   * The offset whose reminder instant is due at {@code now}, or {@code null} when the next unsent
   * reminder lies in the future. The earliest unsent offset is considered first so a missed tick
   * catches up instead of skipping the earliest warning.
   */
  public static Integer dueOffset(
      Instant deadline, List<Integer> offsets, Set<Integer> alreadySent, Instant now) {
    if (deadline == null || offsets == null || offsets.isEmpty()) {
      return null;
    }
    Set<Integer> sent = alreadySent == null ? new HashSet<>() : alreadySent;
    for (Integer offset : offsets.stream().sorted(Comparator.reverseOrder()).toList()) {
      if (sent.contains(offset)) {
        continue;
      }
      Instant at = deadline.minusSeconds(offset * 60L);
      return at.isAfter(now) ? null : offset;
    }
    return null;
  }

  private static Integer reminderTargetMinutes(String nodeType, JsonNode config) {
    if ("TASK".equals(nodeType)) {
      JsonNode taskNode = config.get(FIELD);
      return taskNode != null && taskNode.isIntegralNumber() && inRange(taskNode.bigIntegerValue())
          ? taskNode.intValue()
          : null;
    }
    JsonNode approvalNode = config.get("approvalSlaMinutes");
    if (approvalNode != null && approvalNode.isIntegralNumber()) {
      BigInteger raw = approvalNode.bigIntegerValue();
      if (raw.compareTo(BigInteger.valueOf(MAX_MINUTES)) > 0) {
        return MAX_MINUTES;
      }
      return raw.compareTo(BigInteger.ONE) < 0 ? 1 : raw.intValue();
    }
    return 60;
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
