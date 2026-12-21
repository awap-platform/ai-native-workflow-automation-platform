package com.awap.workflow.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Validation rules and UTC deadline arithmetic for the optional process SLA policy (issue 624). */
class ProcessSlaPolicyTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static ProcessSlaPolicy parse(String json) {
    try {
      return ProcessSlaPolicy.parse(MAPPER.readTree(json));
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static String validate(String json) {
    try {
      return ProcessSlaPolicy.validate(MAPPER.readTree(json));
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  @Test
  void readsSecondsAndMinutesIntoTheCanonicalSecondsForm() {
    ProcessSlaPolicy seconds =
        parse("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[600,1800]}");
    assertThat(seconds.targetSeconds()).isEqualTo(3600L);
    assertThat(seconds.warningOffsetsSeconds()).containsExactly(600L, 1800L);
    assertThat(seconds.offsetsCsv()).isEqualTo("600,1800");

    ProcessSlaPolicy minutes = parse("{\"targetMinutes\":90,\"warningOffsetsMinutes\":[15,30]}");
    assertThat(minutes.targetSeconds()).isEqualTo(5400L);
    assertThat(minutes.warningOffsetsSeconds()).containsExactly(900L, 1800L);
    assertThat(parse("{\"targetSeconds\":120}").warningOffsetsSeconds()).isEmpty();
  }

  @Test
  void computesTheDeadlineAndWarningsInUtc() {
    ProcessSlaPolicy policy = parse("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[300,900]}");
    Instant start = Instant.parse("2026-03-29T00:30:00Z");

    assertThat(policy.deadlineFrom(start)).isEqualTo(Instant.parse("2026-03-29T01:30:00Z"));
    assertThat(policy.warningInstantsFrom(start))
        .containsExactly(
            Instant.parse("2026-03-29T01:15:00Z"), Instant.parse("2026-03-29T01:25:00Z"));
  }

  @Test
  void rebuildsFromThePersistedColumns() {
    assertThat(ProcessSlaPolicy.of(null, null)).isNull();
    ProcessSlaPolicy restored = ProcessSlaPolicy.of(1800L, "60, 300");
    assertThat(restored).isEqualTo(new ProcessSlaPolicy(1800L, List.of(60L, 300L)));
    assertThat(ProcessSlaPolicy.of(1800L, null).warningOffsetsSeconds()).isEmpty();
    assertThat(ProcessSlaPolicy.of(1800L, " ").warningOffsetsSeconds()).isEmpty();
  }

  @Test
  void rejectsZeroNegativeAndOverLimitDurations() {
    assertThat(validate("{\"targetSeconds\":0}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetSeconds\":-60}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetSeconds\":59}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetSeconds\":604801}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetMinutes\":10081}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetMinutes\":0}")).contains("between 60 and 604800");
    assertThat(validate("{\"targetSeconds\":604800}")).isNull();
    assertThat(validate("{\"targetMinutes\":10080}")).isNull();
  }

  @Test
  void rejectsMalformedDurationsAndConflictingKeys() {
    assertThat(validate("{\"targetSeconds\":\"3600\"}")).contains("integer");
    assertThat(validate("{\"targetSeconds\":1.5}")).contains("integer");
    assertThat(validate("{\"targetSeconds\":true}")).contains("integer");
    assertThat(validate("{\"targetSeconds\":3600,\"targetMinutes\":60}")).contains("not both");
    assertThat(validate("{}")).contains("required");
    assertThat(validate("[]")).contains("JSON object");
  }

  @Test
  void rejectsUnknownFieldsAndBadWarningOffsets() {
    assertThat(validate("{\"targetSeconds\":3600,\"target\":1}")).contains("unknown field");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsets\":[60]}"))
        .contains("unknown field");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":\"60\"}"))
        .contains("array");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[0]}"))
        .contains("positive");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[-5]}"))
        .contains("positive");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[3600]}"))
        .contains("shorter than the target");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsMinutes\":[60]}"))
        .contains("shorter than the target");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[300,300]}"))
        .contains("ascending order");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[600,300]}"))
        .contains("ascending order");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[60.5]}"))
        .contains("integer");
    assertThat(
            validate(
                "{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[1,2,3,4,5,6,7,8,9,10,11]}"))
        .contains("at most 10");
    assertThat(
            validate(
                "{\"targetMinutes\":60,\"warningOffsetsSeconds\":[60],"
                    + "\"warningOffsetsMinutes\":[1]}"))
        .contains("not both");
    assertThat(validate("{\"targetSeconds\":3600,\"warningOffsetsSeconds\":[60,300]}")).isNull();
  }

  @Test
  void parseRejectsAnInvalidNode() throws Exception {
    assertThatThrownBy(() -> ProcessSlaPolicy.parse(MAPPER.readTree("{\"targetSeconds\":0}")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("between 60 and 604800");
  }
}
