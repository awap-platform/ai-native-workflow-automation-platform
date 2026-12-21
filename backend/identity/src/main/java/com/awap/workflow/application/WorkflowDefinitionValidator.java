package com.awap.workflow.application;

import com.awap.ai.domain.AiExtractionSchema;
import com.awap.ai.domain.AiGuardrailViolationException;
import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.workflow.domain.NodeRetryPolicy;
import com.awap.workflow.domain.NodeType;
import com.awap.workflow.domain.ProcessSlaPolicy;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * Structural validation of a workflow definition JSON, including the optional process SLA policy
 * (issue 624). Extracted from {@link WorkflowDefinitionService} so that class stays inside its
 * file-size budget.
 */
final class WorkflowDefinitionValidator {

  private final ObjectMapper objectMapper;
  private final SpelExpressionService spelExpressionService;

  WorkflowDefinitionValidator(
      ObjectMapper objectMapper, SpelExpressionService spelExpressionService) {
    this.objectMapper = objectMapper;
    this.spelExpressionService = spelExpressionService;
  }

  ProcessSlaPolicy validate(String json) {
    try {
      JsonNode root = objectMapper.readTree(json);
      JsonNode nodes = root.get("nodes");
      if (nodes == null || !nodes.isArray() || nodes.isEmpty()) {
        throw invalidDefinition();
      }
      Set<String> nodeIds = new HashSet<>();
      for (JsonNode node : nodes) {
        String type = node.path("type").asText(null);
        if (type == null || !isSupportedType(type)) {
          throw invalidDefinition();
        }
        String nodeId = node.path("id").asText(null);
        if (nodeId == null || nodeId.isBlank()) {
          throw invalidDefinition();
        }
        nodeIds.add(nodeId);
        String expression = node.path("expression").asText(null);
        if (expression != null) {
          spelExpressionService.validate(expression);
        }
        String condition = node.path("condition").asText(null);
        if (condition != null) {
          spelExpressionService.validate(condition);
        }
        JsonNode retryPolicy = node.path("config").path("retryPolicy");
        if (!retryPolicy.isMissingNode() && !retryPolicy.isNull()) {
          String retryPolicyError = NodeRetryPolicy.validate(retryPolicy);
          if (retryPolicyError != null) {
            throw new AwapException(
                ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST,
                "Node '" + nodeId + "' has an invalid retryPolicy: " + retryPolicyError);
          }
        }
        if ("TASK".equals(type)) {
          String taskSlaError = com.awap.task.domain.TaskSla.validateConfig(node.path("config"));
          if (taskSlaError != null) {
            throw new AwapException(
                ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST,
                "Node '" + nodeId + "' has an invalid taskSlaMinutes: " + taskSlaError);
          }
        }
        if ("TASK".equals(type)
            || "APPROVAL".equals(type)
            || "AI".equals(type)
            || "AI_TASK".equals(type)) {
          String reminderError =
              com.awap.task.domain.TaskSla.validateReminderOffsetsConfig(type, node.path("config"));
          if (reminderError != null) {
            throw new AwapException(
                ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST,
                "Node '" + nodeId + "' has an invalid reminderOffsetsMinutes: " + reminderError);
          }
        }
        validateExtractionSchema(node, nodeId);
        if ("APPROVAL".equals(type) || "AI".equals(type) || "AI_TASK".equals(type)) {
          JsonNode approvers = node.path("config").path("approvers");
          if (!approvers.isArray() || approvers.isEmpty()) {
            throw new AwapException(
                ErrorCode.VALIDATION_FAILED,
                HttpStatus.BAD_REQUEST,
                "Node '" + nodeId + "' requires at least one approver.");
          }
        }
      }

      JsonNode transitions = root.get("transitions");
      if (transitions == null) {
        transitions = root.get("edges");
      }
      if (transitions != null) {
        if (!transitions.isArray()) {
          throw invalidDefinition();
        }
        for (JsonNode transition : transitions) {
          String from = transition.path("from").asText(null);
          String to = transition.path("to").asText(null);
          if (from == null || to == null || !nodeIds.contains(from) || !nodeIds.contains(to)) {
            throw invalidDefinition();
          }
          String condition = transition.path("condition").asText(null);
          if (condition != null) {
            spelExpressionService.validate(condition);
          }
        }
      }
      validateDiagram(root);
      return WorkflowProcessSlaSupport.requireValid(root);
    } catch (JsonProcessingException ex) {
      throw invalidDefinition();
    }
  }

  /**
   * DI is opaque visual metadata for the engine, but it still has a bounded, validated shape so a
   * hostile definition cannot exhaust memory or store unusable geometry. See issue #368.
   */
  private void validateDiagram(JsonNode root) {
    for (JsonNode node : root.path("nodes")) {
      JsonNode di = node.get("di");
      if (di != null && !di.isNull()) {
        String nodeId = node.path("id").asText("node");
        if (!di.isObject()) {
          throw invalidDiagram("Node '" + nodeId + "' has a non-object di block.");
        }
        requireCoordinate(di, "x", "Node '" + nodeId + "'");
        requireCoordinate(di, "y", "Node '" + nodeId + "'");
        double width = requirePositive(di, "width", "Node '" + nodeId + "'");
        double height = requirePositive(di, "height", "Node '" + nodeId + "'");
        if (width > 100_000 || height > 100_000) {
          throw invalidDiagram("Node '" + nodeId + "' has an out-of-range size.");
        }
        validateOptionalIdentifier(di, "laneId", "Node '" + nodeId + "'");
        validateOptionalIdentifier(di, "poolId", "Node '" + nodeId + "'");
      }
    }

    JsonNode transitions = root.get("transitions");
    if (transitions == null) {
      transitions = root.get("edges");
    }
    if (transitions == null || !transitions.isArray()) {
      return;
    }
    int totalWaypoints = 0;
    for (JsonNode transition : transitions) {
      JsonNode di = transition.get("di");
      if (di != null && !di.isNull()) {
        String transitionId = transition.path("id").asText("transition");
        if (!di.isObject()) {
          throw invalidDiagram("Transition '" + transitionId + "' has a non-object di block.");
        }
        JsonNode waypoints = di.get("waypoints");
        if (waypoints != null && !waypoints.isNull()) {
          if (!waypoints.isArray()) {
            throw invalidDiagram(
                "Transition '" + transitionId + "' di.waypoints must be an array.");
          }
          totalWaypoints += waypoints.size();
          if (totalWaypoints > 10_000) {
            throw invalidDiagram("Diagram exceeds the 10000 waypoint limit.");
          }
          for (JsonNode point : waypoints) {
            if (!point.isObject()) {
              throw invalidDiagram("Transition '" + transitionId + "' has a non-object waypoint.");
            }
            requireCoordinate(point, "x", "Transition '" + transitionId + "' waypoint");
            requireCoordinate(point, "y", "Transition '" + transitionId + "' waypoint");
          }
        }
        JsonNode labelPosition = di.get("labelPosition");
        if (labelPosition != null && !labelPosition.isNull()) {
          if (!labelPosition.isObject()) {
            throw invalidDiagram(
                "Transition '" + transitionId + "' di.labelPosition must be an object.");
          }
          requireCoordinate(labelPosition, "x", "Transition '" + transitionId + "' label");
          requireCoordinate(labelPosition, "y", "Transition '" + transitionId + "' label");
        }
      }
    }
  }

  private double requireCoordinate(JsonNode value, String field, String target) {
    JsonNode coordinate = value.get(field);
    if (coordinate == null || !coordinate.isNumber() || !Double.isFinite(coordinate.asDouble())) {
      throw invalidDiagram(target + " has an invalid di." + field + ".");
    }
    return coordinate.asDouble();
  }

  private double requirePositive(JsonNode value, String field, String target) {
    double number = requireCoordinate(value, field, target);
    if (number <= 0) {
      throw invalidDiagram(target + " has a non-positive di." + field + ".");
    }
    return number;
  }

  private void validateOptionalIdentifier(JsonNode value, String field, String target) {
    JsonNode identifier = value.get(field);
    if (identifier == null || identifier.isNull()) {
      return;
    }
    if (!identifier.isTextual() || identifier.asText().length() > 128) {
      throw invalidDiagram(target + " has an invalid di." + field + ".");
    }
  }

  private AwapException invalidDiagram(String message) {
    return new AwapException(
        ErrorCode.VALIDATION_FAILED,
        HttpStatus.BAD_REQUEST,
        "Invalid diagram geometry: " + message);
  }

  /** Issue #287: an EXTRACT node must carry a valid schema before it can be published. */
  private void validateExtractionSchema(JsonNode node, String nodeId) {
    String action = node.path("config").path("action").asText("SUMMARIZE").toUpperCase(Locale.ROOT);
    if (!"EXTRACT".equals(action)) {
      return;
    }
    JsonNode schema = node.path("config").path("schema");
    if (schema.isMissingNode() || schema.isNull()) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Node '" + nodeId + "' uses EXTRACT but has no schema.");
    }
    try {
      AiExtractionSchema.parse(schema.isTextual() ? schema.asText() : schema.toString());
    } catch (AiGuardrailViolationException ex) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Node '" + nodeId + "' has an invalid extraction schema: " + ex.getMessage());
    }
  }

  private boolean isSupportedType(String type) {
    for (NodeType nodeType : NodeType.values()) {
      if (nodeType.name().equals(type)) {
        return true;
      }
    }
    return false;
  }

  private AwapException invalidDefinition() {
    return new AwapException(
        ErrorCode.VALIDATION_FAILED,
        HttpStatus.BAD_REQUEST,
        "Workflow definition JSON is invalid.");
  }
}
