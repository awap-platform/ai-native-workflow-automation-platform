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
}
