package com.awap.workflow.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

/** Node-level expression/condition validation and transition shape rules (issue 624 extraction). */
class WorkflowDefinitionValidatorTest {

  private final WorkflowDefinitionValidator validator =
      new WorkflowDefinitionValidator(new ObjectMapper(), new SpelExpressionService());

  @Test
  void validatesNodeLevelExpressionsAndConditions() {
    String json =
        "{\"nodes\":[{\"id\":\"start\",\"type\":\"START\",\"expression\":\"#amount > 100\"},"
            + "{\"id\":\"task\",\"type\":\"TASK\",\"condition\":\"#role == 'MANAGER'\"}],"
            + "\"edges\":[{\"from\":\"start\",\"to\":\"task\"}]}";

    assertThat(validator.validate(json)).isNull();
  }

  @Test
  void rejectsANonArrayTransitionsField() {
    assertThatThrownBy(
            () ->
                validator.validate(
                    "{\"nodes\":[{\"id\":\"start\",\"type\":\"START\"}],\"transitions\":{}}"))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
              assertThat(ex.getMessage()).isEqualTo("Workflow definition JSON is invalid.");
            });
  }

  @Test
  void validatesTheOptionalTaskSlaMinutesOnTaskNodes() {
    assertThat(
            validator.validate(
                "{\"nodes\":[{\"id\":\"t\",\"type\":\"TASK\","
                    + "\"config\":{\"taskSlaMinutes\":30}}]}"))
        .isNull();
    assertThat(validator.validate("{\"nodes\":[{\"id\":\"t\",\"type\":\"TASK\",\"config\":{}}]}"))
        .isNull();

    for (String bad :
        java.util.List.of(
            "{\"taskSlaMinutes\":0}",
            "{\"taskSlaMinutes\":-1}",
            "{\"taskSlaMinutes\":10081}",
            "{\"taskSlaMinutes\":\"30\"}",
            "{\"taskSlaMinutes\":1.5}")) {
      assertThatThrownBy(
              () ->
                  validator.validate(
                      "{\"nodes\":[{\"id\":\"t\",\"type\":\"TASK\",\"config\":" + bad + "}]}"))
          .isInstanceOfSatisfying(
              AwapException.class,
              ex -> {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(ex.getMessage()).contains("taskSlaMinutes");
              });
    }
  }

  @Test
  void ignoresATaskSlaOnANonTaskNode() {
    assertThat(
            validator.validate(
                "{\"nodes\":[{\"id\":\"s\",\"type\":\"START\","
                    + "\"config\":{\"taskSlaMinutes\":0}}]}"))
        .isNull();
  }

  @Test
  void rejectsUnknownNodeTypesAndBlankIds() {
    assertThatThrownBy(
            () -> validator.validate("{\"nodes\":[{\"id\":\"start\",\"type\":\"NOPE\"}]}"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> validator.validate("{\"nodes\":[{\"type\":\"START\"}]}"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void validatesReminderOffsetsOnTaskAndApprovalNodes() {
    assertThat(
            validator.validate(
                "{\"nodes\":[{\"id\":\"t\",\"type\":\"TASK\",\"config\":"
                    + "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[5,15]}}]}"))
        .isNull();
    assertThat(
            validator.validate(
                "{\"nodes\":[{\"id\":\"a\",\"type\":\"APPROVAL\",\"config\":"
                    + "{\"approvers\":[\"role:MANAGER\"],\"reminderOffsetsMinutes\":[10]}}]}"))
        .isNull();

    for (String config :
        java.util.List.of(
            "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[0]}",
            "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[60]}",
            "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[15,5]}",
            "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":[5,5]}",
            "{\"taskSlaMinutes\":60,\"reminderOffsetsMinutes\":\"5\"}",
            "{\"reminderOffsetsMinutes\":[5]}")) {
      assertThatThrownBy(
              () ->
                  validator.validate(
                      "{\"nodes\":[{\"id\":\"t\",\"type\":\"TASK\",\"config\":" + config + "}]}"))
          .isInstanceOfSatisfying(
              AwapException.class,
              ex -> {
                assertThat(ex.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
                assertThat(ex.getMessage()).contains("reminderOffsetsMinutes");
              });
    }
  }
}
