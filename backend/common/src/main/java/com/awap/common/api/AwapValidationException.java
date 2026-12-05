package com.awap.common.api;

import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * A validation failure that carries field-level violations (issue #422 / WP-29).
 *
 * <p>Bean validation failures already become {@code ProblemDetails.errors[]} through {@link
 * GlobalExceptionHandler}. Use cases that validate business rules a bean constraint cannot see
 * (tenant slug, e-mail local part, password history) need the same shape, so they throw this
 * exception instead of collapsing every violation into one prose {@code detail}.
 */
public class AwapValidationException extends AwapException {

  private final List<ProblemDetails.FieldViolation> errors;

  public AwapValidationException(String detail, List<ProblemDetails.FieldViolation> errors) {
    super(ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, detail);
    this.errors = List.copyOf(errors);
  }

  public List<ProblemDetails.FieldViolation> errors() {
    return errors;
  }
}
