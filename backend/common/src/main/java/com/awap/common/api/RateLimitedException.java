package com.awap.common.api;

import org.springframework.http.HttpStatus;

/**
 * A {@code 429} that also carries the {@code Retry-After} hint the client needs (issue #424).
 *
 * <p>Handled by {@link GlobalExceptionHandler} before the generic {@link AwapException} branch so
 * the header is always present on a rate-limited response.
 */
public class RateLimitedException extends AwapException {

  private final long retryAfterSeconds;

  public RateLimitedException(ErrorCode errorCode, String message, long retryAfterSeconds) {
    super(errorCode, HttpStatus.TOO_MANY_REQUESTS, message);
    this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
  }

  public long retryAfterSeconds() {
    return retryAfterSeconds;
  }
}
