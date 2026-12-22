package com.awap.incident.domain;

import com.awap.common.api.AwapException;
import java.util.Collection;
import java.util.Objects;

/** Severity classification rules and validated override handling (issue 630). */
public final class IncidentClassification {

  private IncidentClassification() {}

  /**
   * Classifies the impact criteria and applies an optional override. The highest matching baseline
   * wins. Downgrading the baseline requires a non-blank justification; an empty impact set is a
   * validation error.
   */
  public static Result classify(
      Collection<IncidentImpact> impacts, IncidentSeverity override, String justification) {
    if (impacts == null || impacts.isEmpty()) {
      throw AwapException.validation("At least one impact is required.");
    }
    IncidentSeverity baseline = null;
    for (IncidentImpact impact : impacts) {
      if (impact == null) {
        throw AwapException.validation("Impact must not be null.");
      }
      if (baseline == null || impact.defaultSeverity().ordinal() < baseline.ordinal()) {
        baseline = impact.defaultSeverity();
      }
    }
    if (override == null) {
      return new Result(baseline, baseline, false, null);
    }
    String trimmed = justification == null ? null : justification.trim();
    if (override.ordinal() > baseline.ordinal() && (trimmed == null || trimmed.isEmpty())) {
      throw AwapException.validation("A justification is required when downgrading an incident.");
    }
    if (override == baseline) {
      return new Result(
          baseline, baseline, false, trimmed == null || trimmed.isEmpty() ? null : trimmed);
    }
    return new Result(
        override, baseline, true, trimmed == null || trimmed.isEmpty() ? null : trimmed);
  }

  /** Classification outcome: effective severity, baseline and override evidence. */
  public record Result(
      IncidentSeverity severity,
      IncidentSeverity defaultSeverity,
      boolean overrideApplied,
      String justification) {
    public Result {
      Objects.requireNonNull(severity, "severity");
      Objects.requireNonNull(defaultSeverity, "defaultSeverity");
    }
  }
}
