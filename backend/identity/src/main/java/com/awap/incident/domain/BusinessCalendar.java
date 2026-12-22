package com.awap.incident.domain;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * UTC business calendar used by the incident SLA timers (issue 630). Weekends are non-business
 * days; holidays are injected as UTC dates. One business day preserves the instants time of day and
 * advances to the next business day; the weekly release window is Monday 09:00 UTC.
 */
public final class BusinessCalendar {

  private static final LocalTime RELEASE_TIME = LocalTime.of(9, 0);

  private final Set<LocalDate> holidays;

  public BusinessCalendar(Set<LocalDate> holidays) {
    this.holidays = holidays == null ? Set.of() : Collections.unmodifiableSet(holidays);
  }

  /** Parses a comma-separated list of UTC holiday dates (YYYY-MM-DD); blank yields no holidays. */
  public static BusinessCalendar fromCsv(String csv) {
    if (csv == null || csv.isBlank()) {
      return new BusinessCalendar(Set.of());
    }
    Set<LocalDate> dates = new LinkedHashSet<>();
    Arrays.stream(csv.split(","))
        .map(String::trim)
        .filter(value -> !value.isEmpty())
        .map(LocalDate::parse)
        .forEach(dates::add);
    return new BusinessCalendar(dates);
  }

  public boolean isBusinessDay(LocalDate date) {
    DayOfWeek day = date.getDayOfWeek();
    return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY && !holidays.contains(date);
  }

  /** Adds {@code days} business days to the instant, keeping its UTC time of day. */
  public Instant addBusinessDays(Instant start, int days) {
    if (days < 0) {
      throw new IllegalArgumentException("days must not be negative");
    }
    LocalDate date = start.atZone(ZoneOffset.UTC).toLocalDate();
    int remaining = days;
    while (remaining > 0) {
      date = date.plusDays(1);
      if (isBusinessDay(date)) {
        remaining--;
      }
    }
    return date.atTime(start.atZone(ZoneOffset.UTC).toLocalTime()).toInstant(ZoneOffset.UTC);
  }

  /** Returns the next weekly release window (Monday 09:00 UTC) strictly after {@code after}. */
  public Instant nextReleaseAfter(Instant after) {
    LocalDate date = after.atZone(ZoneOffset.UTC).toLocalDate();
    while (true) {
      Instant candidate = date.atTime(RELEASE_TIME).toInstant(ZoneOffset.UTC);
      if (date.getDayOfWeek() == DayOfWeek.MONDAY && candidate.isAfter(after)) {
        return candidate;
      }
      date = date.plusDays(1);
    }
  }
}
