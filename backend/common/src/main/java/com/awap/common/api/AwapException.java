package com.awap.common.api;

import org.springframework.http.HttpStatus;

/** Base application exception carrying an AWAP error code and an HTTP status. */
public class AwapException extends RuntimeException {

  private final ErrorCode errorCode;
  private final HttpStatus status;

  public AwapException(ErrorCode errorCode, HttpStatus status, String detail) {
    super(detail);
    this.errorCode = errorCode;
    this.status = status;
  }

  public AwapException(ErrorCode errorCode, HttpStatus status, String detail, Throwable cause) {
    super(detail, cause);
    this.errorCode = errorCode;
    this.status = status;
  }

  public ErrorCode errorCode() {
    return errorCode;
  }

  public HttpStatus status() {
    return status;
  }

  /** Builds a 400 validation failure without making domain callers import Spring types. */
  public static AwapException validation(String detail) {
    return new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, detail);
  }

  /** Builds a 409 state conflict without making domain callers import Spring types. */
  public static AwapException conflict(String detail) {
    return new AwapException(ErrorCode.RESOURCE_CONFLICT, HttpStatus.CONFLICT, detail);
  }

  /** Builds a 404 not-found failure without making domain callers import Spring types. */
  public static AwapException notFound(String detail) {
    return new AwapException(ErrorCode.RESOURCE_NOT_FOUND, HttpStatus.NOT_FOUND, detail);
  }
}
