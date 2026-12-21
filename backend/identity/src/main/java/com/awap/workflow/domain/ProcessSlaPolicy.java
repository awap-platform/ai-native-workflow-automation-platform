package com.awap.workflow.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Optional process-level SLA target declared in a workflow definition (issue 624).
 *
 * <p>A definition carries {@code processSla} with a target duration and optional warning offsets.
 * Seconds keys ({@code targetSeconds}, {@code warningOffsetsSeconds}) or minutes keys ({@code
 * targetMinutes}, {@code warningOffsetsMinutes}) are accepted, but each pair is mutually exclusive.
 * Persistence and API responses always use the canonical seconds form. With no policy, an instance
 * has no deadline and existing definitions stay valid.
 *
 * <p>All deadlines are computed from the start instant in UTC; nothing depends on the server
 * default time zone.
 */
public record ProcessSlaPolicy(long targetSeconds, List<Long> warningOffsetsSeconds) {

  /** Field name inside the definition JSON. */
  public static final String FIELD = "processSla";

  /** Lower bound: one minute. Sub-minute targets only create noise on warning fan-out. */
  public static final long MIN_TARGET_SECONDS = 60;

  /** Upper bound: seven days. */
  public static final long MAX_TARGET_SECONDS = 7L * 24 * 60 * 60;

  /** Upper bound on warning offsets per policy. */
  public static final int MAX_WARNING_OFFSETS = 10;

  private static final Set<String> ALLOWED_FIELDS =
      Set.of("targetSeconds", "targetMinutes", "warningOffsetsSeconds", "warningOffsetsMinutes");

  public ProcessSlaPolicy {
    warningOffsetsSeconds =
        warningOffsetsSeconds == null ? List.of() : List.copyOf(warningOffsetsSeconds);
  }

  /**
   * Validates the {@code processSla} node of a definition.
   *
   * @return {@code null} when the node is a valid policy, otherwise the reason that makes it
   *     invalid
   */
  public static String validate(JsonNode node) {
    return inspect(node).error;
  }

  /**
   * Builds the canonical policy from an already validated node. Call {@link #validate(JsonNode)}
   * first; an invalid node is rejected with {@link IllegalArgumentException}.
   */
  public static ProcessSlaPolicy parse(JsonNode node) {
    Reading reading = inspect(node);
    if (reading.error != null) {
      throw new IllegalArgumentException(reading.error);
    }
    return new ProcessSlaPolicy(reading.targetSeconds, reading.offsets);
  }

  /** Rebuilds a stored policy from the persisted columns; a {@code null} target means no policy. */
  public static ProcessSlaPolicy of(Long targetSeconds, String offsetsCsv) {
    if (targetSeconds == null) {
      return null;
    }
    return new ProcessSlaPolicy(targetSeconds, parseOffsetsCsv(offsetsCsv));
  }

  /** Parses the CSV column form ({@code "600,300"}); null and blank yield an empty list. */
  public static List<Long> parseOffsetsCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return List.of();
    }
    List<Long> offsets = new ArrayList<>();
    for (String part : csv.split(",")) {
      String trimmed = part.trim();
      if (!trimmed.isEmpty()) {
        offsets.add(Long.parseLong(trimmed));
      }
    }
    return List.copyOf(offsets);
  }

  /** UTC deadline for an instance that started at {@code startUtc}. */
  public Instant deadlineFrom(Instant startUtc) {
    return startUtc.plusSeconds(targetSeconds);
  }

  /**
   * Warning instants in ascending time order. An offset of {@code N} seconds fires {@code N}
   * seconds before the deadline.
   */
  public List<Instant> warningInstantsFrom(Instant startUtc) {
    Instant deadline = deadlineFrom(startUtc);
    return warningOffsetsSeconds.stream()
        .map(offset -> deadline.minusSeconds(offset))
        .sorted()
        .toList();
  }

  /** Canonical CSV column form of the warning offsets. */
  public String offsetsCsv() {
    return warningOffsetsSeconds.stream().map(String::valueOf).collect(Collectors.joining(","));
  }

  private record Reading(String error, long targetSeconds, List<Long> offsets) {}

  private static Reading reading(String error) {
    return new Reading(error, 0L, List.of());
  }

  private static Reading inspect(JsonNode node) {
    if (node == null || !node.isObject()) {
      return reading("must be a JSON object");
    }
    List<String> unknown = new ArrayList<>();
    node.fieldNames().forEachRemaining(name -> unknown.add(name));
    for (String name : unknown) {
      if (!ALLOWED_FIELDS.contains(name)) {
        return reading("has an unknown field '" + name + "'");
      }
    }
    boolean hasSeconds = node.hasNonNull("targetSeconds");
    boolean hasMinutes = node.hasNonNull("targetMinutes");
    if (hasSeconds && hasMinutes) {
      return reading("specify either targetSeconds or targetMinutes, not both");
    }
    if (!hasSeconds && !hasMinutes) {
      return reading("targetSeconds or targetMinutes is required");
    }
    JsonNode targetNode = hasSeconds ? node.get("targetSeconds") : node.get("targetMinutes");
    if (!targetNode.isIntegralNumber()) {
      return reading("the target duration must be an integer number of seconds or minutes");
    }
    String targetRange =
        "the target duration must be between "
            + MIN_TARGET_SECONDS
            + " and "
            + MAX_TARGET_SECONDS
            + " seconds";
    BigInteger rawTarget = targetNode.bigIntegerValue();
    if (rawTarget.signum() <= 0) {
      return reading(targetRange);
    }
    BigInteger scaledTarget = rawTarget.multiply(BigInteger.valueOf(hasMinutes ? 60L : 1L));
    if (scaledTarget.compareTo(BigInteger.valueOf(MIN_TARGET_SECONDS)) < 0
        || scaledTarget.compareTo(BigInteger.valueOf(MAX_TARGET_SECONDS)) > 0) {
      return reading(targetRange);
    }
    long targetSeconds = scaledTarget.longValue();

    boolean offsetsSeconds = node.hasNonNull("warningOffsetsSeconds");
    boolean offsetsMinutes = node.hasNonNull("warningOffsetsMinutes");
    if (offsetsSeconds && offsetsMinutes) {
      return reading("specify either warningOffsetsSeconds or warningOffsetsMinutes, not both");
    }
    List<Long> offsets = new ArrayList<>();
    if (offsetsSeconds || offsetsMinutes) {
      JsonNode array =
          offsetsSeconds ? node.get("warningOffsetsSeconds") : node.get("warningOffsetsMinutes");
      if (!array.isArray()) {
        return reading("warning offsets must be an array");
      }
      if (array.size() > MAX_WARNING_OFFSETS) {
        return reading("at most " + MAX_WARNING_OFFSETS + " warning offsets are allowed");
      }
      BigInteger multiplier = BigInteger.valueOf(offsetsMinutes ? 60L : 1L);
      long previous = 0L;
      for (JsonNode entry : array) {
        if (!entry.isIntegralNumber()) {
          return reading("warning offsets must be integer numbers of seconds or minutes");
        }
        BigInteger raw = entry.bigIntegerValue();
        if (raw.signum() <= 0) {
          return reading("warning offsets must be positive");
        }
        BigInteger scaled = raw.multiply(multiplier);
        if (scaled.compareTo(BigInteger.valueOf(targetSeconds)) >= 0) {
          return reading("warning offsets must be shorter than the target duration");
        }
        long offsetSeconds = scaled.longValue();
        if (offsetSeconds <= previous) {
          return reading("warning offsets must be in ascending order without duplicates");
        }
        previous = offsetSeconds;
        offsets.add(offsetSeconds);
      }
    }
    return new Reading(null, targetSeconds, List.copyOf(offsets));
  }
}
