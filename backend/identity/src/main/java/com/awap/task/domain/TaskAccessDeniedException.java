package com.awap.task.domain;

/**
 * Framework-free denial raised by {@link TaskAccessPolicy}. The application layer maps it to the
 * public {@code TASK_ACCESS_DENIED} error (HTTP 403) so the domain stays free of Spring and HTTP
 * types (see ADR-0011 and {@code docs/backend-module-boundaries.md}).
 */
public class TaskAccessDeniedException extends RuntimeException {

  public TaskAccessDeniedException(String message) {
    super(message);
  }
}
