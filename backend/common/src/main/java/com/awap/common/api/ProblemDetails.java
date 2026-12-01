package com.awap.common.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import java.time.Instant;
import java.util.List;

/** RFC 7807 Problem Details representation, extended with an AWAP error code. */
public record ProblemDetails(
    URI type,
    String title,
    int status,
    String detail,
    URI instance,
    String code,
    Instant timestamp,
    @JsonInclude(JsonInclude.Include.NON_NULL) List<FieldViolation> errors) {

  /** Convenience constructor for responses without field-level validation errors. */
  public ProblemDetails(
      URI type,
      String title,
      int status,
      String detail,
      URI instance,
      String code,
      Instant timestamp) {
    this(type, title, status, detail, instance, code, timestamp, null);
  }

  /** A single field-level validation failure (WP-29). */
  public record FieldViolation(String field, String message, String code) {}
}
