package com.awap.task.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Task-level SLA validation, UTC deadline arithmetic and precedence rules (issue 625). */
class TaskSlaTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static String validateConfig(String json) {
    try {
      return TaskSla.validateConfig(MAPPER.readTree(json));
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  @Test
  void computesTheDeadlineFromTheCreationInstantInUtc() {
    Instant start = Instant.parse("2026-03-29T00:30:00Z");

    assertThat(TaskSla.deadlineFrom(start, 30)).isEqualTo(Instant.parse("2026-03-29T01:00:00Z"));
    assertThat(TaskSla.deadlineFrom(start, 60)).isEqualTo(Instant.parse("2026-03-29T01:30:00Z"));
    assertThat(TaskSla.deadlineFrom(start, 10_080)).isEqualTo(start.plusSeconds(10_080L * 60));
  }

  @Test
  void acceptsTheBoundariesAndRejectsZeroNegativeAndOverLimitValues() {
    assertThat(TaskSla.validate(null)).isNull();
    assertThat(TaskSla.validate(1)).isNull();
    assertThat(TaskSla.validate(60)).isNull();
    assertThat(TaskSla.validate(10_080)).isNull();

    assertThat(TaskSla.validate(0)).contains("between 1 and 10080 minutes");
    assertThat(TaskSla.validate(-5)).contains("between 1 and 10080 minutes");
    assertThat(TaskSla.validate(10_081)).contains("between 1 and 10080 minutes");
  }

  @Test
  void validatesTheNodeConfigAndRejectsMalformedDurationTypes() {
    assertThat(validateConfig("{}")).isNull();
    assertThat(validateConfig("{\"taskSlaMinutes\":null}")).isNull();
    assertThat(validateConfig("{\"taskSlaMinutes\":30}")).isNull();
    assertThat(validateConfig("{\"taskSlaMinutes\":10080}")).isNull();

    assertThat(validateConfig("{\"taskSlaMinutes\":\"30\"}")).contains("integer");
    assertThat(validateConfig("{\"taskSlaMinutes\":30.5}")).contains("integer");
    assertThat(validateConfig("{\"taskSlaMinutes\":true}")).contains("integer");
    assertThat(validateConfig("{\"taskSlaMinutes\":0}")).contains("between 1 and 10080 minutes");
    assertThat(validateConfig("{\"taskSlaMinutes\":-1}")).contains("between 1 and 10080 minutes");
    assertThat(validateConfig("{\"taskSlaMinutes\":10081}"))
        .contains("between 1 and 10080 minutes");
    assertThat(validateConfig("[]")).isNull();
  }

  @Test
  void readsValidConfigValuesAndIgnoresInvalidOnes() throws Exception {
    assertThat(TaskSla.fromConfig(MAPPER.readTree("{\"taskSlaMinutes\":45}"))).isEqualTo(45);
    assertThat(TaskSla.fromConfig(MAPPER.readTree("{}"))).isNull();
    assertThat(TaskSla.fromConfig(MAPPER.readTree("{\"taskSlaMinutes\":0}"))).isNull();
  }

  @Test
  void approvalDeadlineWinsOverATaskSlaInBothOrders() {
    Instant now = Instant.parse("2026-06-01T08:00:00Z");
    Instant approvalDeadline = Instant.parse("2026-06-01T09:00:00Z");

    TaskSla.Resolution approvalWins = TaskSla.resolve(30, approvalDeadline, 60, now);
    assertThat(approvalWins.source()).isEqualTo(TaskSlaSource.APPROVAL);
    assertThat(approvalWins.escalateAt()).isEqualTo(approvalDeadline);
    assertThat(approvalWins.targetMinutes()).isEqualTo(60);

    TaskSla.Resolution taskOnly = TaskSla.resolve(30, null, null, now);
    assertThat(taskOnly.source()).isEqualTo(TaskSlaSource.TASK);
    assertThat(taskOnly.escalateAt()).isEqualTo(Instant.parse("2026-06-01T08:30:00Z"));
    assertThat(taskOnly.targetMinutes()).isEqualTo(30);

    TaskSla.Resolution none = TaskSla.resolve(null, null, null, now);
    assertThat(none.escalateAt()).isNull();
    assertThat(none.source()).isNull();
    assertThat(none.targetMinutes()).isNull();
    assertThat(none).isSameAs(TaskSla.Resolution.NONE);
  }

  @Test
  void validatesReminderOffsetsBoundsAndOrdering() {
    assertThat(TaskSla.validateReminderOffsets(60, null)).isNull();
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of())).isNull();
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(5, 15))).isNull();
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(1, 59))).isNull();

    assertThat(TaskSla.validateReminderOffsets(null, java.util.List.of(5)))
        .contains("require an SLA target");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(0))).contains("positive");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(-3))).contains("positive");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(60)))
        .contains("shorter than the SLA target");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(61)))
        .contains("shorter than the SLA target");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(15, 5)))
        .contains("ascending order");
    assertThat(TaskSla.validateReminderOffsets(60, java.util.List.of(5, 5)))
        .contains("ascending order");
    assertThat(TaskSla.validateReminderOffsets(600, java.util.List.of(1, 2, 3, 4, 5, 6)))
        .contains("at most 5");
  }

  @Test
  void validatesReminderOffsetsNodeConfigForTaskAndApprovalNodes() throws Exception {
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK", MAPPER.readTree("{\"taskSlaMinutes\":30}")))
        .isNull();
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree("{\"taskSlaMinutes\":30,\"reminderOffsetsMinutes\":[5,15]}")))
        .isNull();
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "APPROVAL", MAPPER.readTree("{\"reminderOffsetsMinutes\":[10]}")))
        .isNull();
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "APPROVAL",
                MAPPER.readTree("{\"approvalSlaMinutes\":120,\"reminderOffsetsMinutes\":[30]}")))
        .isNull();

    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK", MAPPER.readTree("{\"reminderOffsetsMinutes\":[5]}")))
        .contains("require an SLA target");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree("{\"taskSlaMinutes\":30,\"reminderOffsetsMinutes\":\"5\"}")))
        .contains("array of integer minutes");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree("{\"taskSlaMinutes\":30,\"reminderOffsetsMinutes\":[5.5]}")))
        .contains("array of integer minutes");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK", MAPPER.readTree("{\"taskSlaMinutes\":30,\"reminderOffsetsMinutes\":[30]}")))
        .contains("shorter than the SLA target");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "APPROVAL", MAPPER.readTree("{\"reminderOffsetsMinutes\":[0]}")))
        .contains("positive");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree("{\"taskSlaMinutes\":90,\"reminderOffsetsMinutes\":[60,30]}")))
        .contains("ascending order");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree(
                    "{\"taskSlaMinutes\":10080," + "\"reminderOffsetsMinutes\":[1,2,3,4,5,6]}")))
        .contains("at most 5");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "TASK",
                MAPPER.readTree("{\"taskSlaMinutes\":10080,\"reminderOffsetsMinutes\":[10081]}")))
        .contains("shorter than the SLA target");
    assertThat(
            TaskSla.validateReminderOffsetsConfig(
                "APPROVAL",
                MAPPER.readTree("{\"approvalSlaMinutes\":20000,\"reminderOffsetsMinutes\":[10]}")))
        .isNull();
  }

  @Test
  void readsReminderOffsetsFromConfigAndRoundTripsCsv() throws Exception {
    assertThat(TaskSla.reminderOffsetsFromConfig(MAPPER.readTree("{}"))).isEmpty();
    assertThat(
            TaskSla.reminderOffsetsFromConfig(
                MAPPER.readTree("{\"reminderOffsetsMinutes\":[5,15]}")))
        .containsExactly(5, 15);
    assertThat(TaskSla.reminderOffsetsFromConfig(MAPPER.readTree("[]"))).isEmpty();
    assertThat(
            TaskSla.reminderOffsetsFromConfig(
                MAPPER.readTree("{\"reminderOffsetsMinutes\":[5.5]}")))
        .isEmpty();
    assertThat(TaskSla.offsetsCsv(java.util.List.of(15, 5))).isEqualTo("5,15");
    assertThat(TaskSla.offsetsCsv(java.util.List.of())).isNull();
    assertThat(TaskSla.parseOffsetsCsv("5,15")).containsExactly(5, 15);
    assertThat(TaskSla.parseOffsetsCsv(null)).isEmpty();
    assertThat(TaskSla.parseOffsetsCsv(" ")).isEmpty();
    assertThat(TaskSla.parseOffsetsCsv("15,5")).containsExactly(15, 5);
  }

  @Test
  void computesReminderInstantsDueOffsetAndNextInstant() {
    Instant deadline = Instant.parse("2026-06-01T10:00:00Z");
    java.util.List<Integer> offsets = java.util.List.of(5, 15);
    assertThat(TaskSla.reminderInstants(deadline, offsets))
        .containsExactly(
            Instant.parse("2026-06-01T09:45:00Z"), Instant.parse("2026-06-01T09:55:00Z"));
    assertThat(TaskSla.reminderInstants(deadline, java.util.List.of())).isEmpty();
    assertThat(TaskSla.reminderInstants(null, offsets)).isEmpty();

    assertThat(TaskSla.nextReminderInstant(deadline, offsets, java.util.Set.of()))
        .isEqualTo(Instant.parse("2026-06-01T09:45:00Z"));
    assertThat(TaskSla.nextReminderInstant(deadline, offsets, java.util.Set.of(15)))
        .isEqualTo(Instant.parse("2026-06-01T09:55:00Z"));
    assertThat(TaskSla.nextReminderInstant(deadline, offsets, java.util.Set.of(5, 15))).isNull();
    assertThat(TaskSla.nextReminderInstant(null, offsets, java.util.Set.of())).isNull();
    assertThat(TaskSla.nextReminderInstant(deadline, java.util.List.of(), java.util.Set.of()))
        .isNull();

    assertThat(
            TaskSla.dueOffset(
                deadline, offsets, java.util.Set.of(), Instant.parse("2026-06-01T09:00:00Z")))
        .isNull();
    assertThat(
            TaskSla.dueOffset(
                deadline, offsets, java.util.Set.of(), Instant.parse("2026-06-01T09:45:00Z")))
        .isEqualTo(15);
    assertThat(
            TaskSla.dueOffset(
                deadline, offsets, java.util.Set.of(15), Instant.parse("2026-06-01T09:56:00Z")))
        .isEqualTo(5);
    assertThat(
            TaskSla.dueOffset(
                deadline, offsets, java.util.Set.of(5, 15), Instant.parse("2026-06-01T09:56:00Z")))
        .isNull();
    assertThat(TaskSla.dueOffset(null, offsets, java.util.Set.of(), deadline)).isNull();
    assertThat(TaskSla.dueOffset(deadline, java.util.List.of(), java.util.Set.of(), deadline))
        .isNull();
  }

  @Test
  void reminderInstantsStayUtcAcrossADstTransition() {
    // Europe/Berlin springs forward at 02:00 local on 2026-03-29; the deadline instant and every
    // reminder instant are pure UTC arithmetic, so the local wall-clock jump changes nothing.
    Instant deadline =
        java.time.ZonedDateTime.of(2026, 3, 29, 3, 30, 0, 0, java.time.ZoneId.of("Europe/Berlin"))
            .toInstant();
    assertThat(TaskSla.reminderInstants(deadline, java.util.List.of(30)))
        .containsExactly(Instant.parse("2026-03-29T01:00:00Z"));
    assertThat(TaskSla.reminderInstants(deadline, java.util.List.of(120)))
        .containsExactly(Instant.parse("2026-03-28T23:30:00Z"));
  }
}
