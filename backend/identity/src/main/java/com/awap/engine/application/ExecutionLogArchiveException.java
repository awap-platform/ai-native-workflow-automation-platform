package com.awap.engine.application;

/** Raised when an execution-log batch could not be archived before deletion (issue 653). */
public class ExecutionLogArchiveException extends RuntimeException {

  public ExecutionLogArchiveException(String message, Throwable cause) {
    super(message, cause);
  }
}
