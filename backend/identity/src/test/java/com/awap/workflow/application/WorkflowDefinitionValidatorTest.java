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
  void rejectsUnknownNodeTypesAndBlankIds() {
    assertThatThrownBy(
            () -> validator.validate("{\"nodes\":[{\"id\":\"start\",\"type\":\"NOPE\"}]}"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> validator.validate("{\"nodes\":[{\"type\":\"START\"}]}"))
        .isInstanceOf(AwapException.class);
  }
}
