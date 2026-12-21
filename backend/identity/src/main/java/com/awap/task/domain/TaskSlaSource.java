package com.awap.task.domain;

/**
 * Origin of a task's SLA deadline (issue 625): approval node, task node/manual creation or manual
 * escalation.
 */
public enum TaskSlaSource {
  APPROVAL,
  TASK,
  MANUAL
}
