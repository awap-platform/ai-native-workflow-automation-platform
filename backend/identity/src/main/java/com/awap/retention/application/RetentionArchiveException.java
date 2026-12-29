package com.awap.retention.application;

/** Raised when a workflow data retention batch could not be archived (issue 654). */
public class RetentionArchiveException extends RuntimeException {

  public RetentionArchiveException(String message, Throwable cause) {
    super(message, cause);
  }
}
