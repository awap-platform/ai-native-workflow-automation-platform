package com.awap.incident.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Deadline timer arithmetic across weekend and holiday business-day boundaries (issue 630). */
class IncidentSlaPolicyTest {

  private static final BusinessCalendar CALENDAR =
      new BusinessCalendar(Set.of(LocalDate.parse("2026-06-15")));

  @Test
  void sev1UsesFifteenMinuteResponseAndFourHourResolution() {
    Instant opened = Instant.parse("2026-06-12T10:00:00Z");
    IncidentSlaPolicy.Deadlines deadlines =
        IncidentSlaPolicy.deadlines(opened, IncidentSeverity.SEV1, CALENDAR);
    assertThat(deadlines.responseDueAt()).isEqualTo(Instant.parse("2026-06-12T10:15:00Z"));
    assertThat(deadlines.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-12T14:00:00Z"));
  }

  @Test
  void sev2ResolutionSkipsWeekendsAndHolidays() {
    Instant friday = Instant.parse("2026-06-12T16:30:00Z");
    IncidentSlaPolicy.Deadlines fridayDeadlines =
        IncidentSlaPolicy.deadlines(friday, IncidentSeverity.SEV2, CALENDAR);
    assertThat(fridayDeadlines.responseDueAt()).isEqualTo(Instant.parse("2026-06-12T17:30:00Z"));
    assertThat(fridayDeadlines.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-16T16:30:00Z"));

    Instant saturday = Instant.parse("2026-06-13T10:00:00Z");
    assertThat(
            IncidentSlaPolicy.deadlines(saturday, IncidentSeverity.SEV2, CALENDAR)
                .resolutionDueAt())
        .isEqualTo(Instant.parse("2026-06-16T10:00:00Z"));
  }

  @Test
  void sev3UsesOneBusinessDayResponseAndTheNextReleaseWindow() {
    Instant opened = Instant.parse("2026-06-12T10:00:00Z");
    IncidentSlaPolicy.Deadlines deadlines =
        IncidentSlaPolicy.deadlines(opened, IncidentSeverity.SEV3, CALENDAR);
    assertThat(deadlines.responseDueAt()).isEqualTo(Instant.parse("2026-06-16T10:00:00Z"));
    assertThat(deadlines.resolutionDueAt()).isEqualTo(Instant.parse("2026-06-22T09:00:00Z"));
  }

  @Test
  void nextReleasePicksMondayNineUtcStrictlyAfterTheInstant() {
    BusinessCalendar calendar = BusinessCalendar.fromCsv("");
    assertThat(calendar.nextReleaseAfter(Instant.parse("2026-06-15T08:00:00Z")))
        .isEqualTo(Instant.parse("2026-06-15T09:00:00Z"));
    assertThat(calendar.nextReleaseAfter(Instant.parse("2026-06-15T09:00:00Z")))
        .isEqualTo(Instant.parse("2026-06-22T09:00:00Z"));
  }

  @Test
  void parsesHolidayCsvAndValidatesArguments() {
    BusinessCalendar parsed = BusinessCalendar.fromCsv("2026-01-01, ,2026-12-25");
    assertThat(parsed.isBusinessDay(LocalDate.parse("2026-01-01"))).isFalse();
    assertThat(parsed.isBusinessDay(LocalDate.parse("2026-12-25"))).isFalse();
    assertThat(parsed.isBusinessDay(LocalDate.parse("2026-01-02"))).isTrue();
    assertThat(new BusinessCalendar(null).isBusinessDay(LocalDate.parse("2026-01-03"))).isFalse();

    assertThatThrownBy(() -> parsed.addBusinessDays(Instant.parse("2026-01-02T00:00:00Z"), -1))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> IncidentSlaPolicy.deadlines(null, IncidentSeverity.SEV1, parsed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () -> IncidentSlaPolicy.deadlines(Instant.parse("2026-01-02T00:00:00Z"), null, parsed))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(IncidentStatus.OPEN.canTransitionTo(null)).isFalse();
    assertThat(IncidentStatus.CLOSED.isTerminal()).isTrue();
  }
}
