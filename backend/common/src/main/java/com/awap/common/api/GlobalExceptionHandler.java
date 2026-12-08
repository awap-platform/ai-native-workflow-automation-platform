package com.awap.common.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import java.net.URI;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Central exception handler returning RFC 7807 Problem Details. */
@RestControllerAdvice
public class GlobalExceptionHandler {

  private static final Logger LOGGER = LoggerFactory.getLogger(GlobalExceptionHandler.class);

  /** Upper bound on the reported field errors so a pathological payload cannot flood a response. */
  private static final int MAX_FIELD_ERRORS = 50;

  /** Rate limits always answer with the {@code Retry-After} hint (issue #424). */
  @ExceptionHandler(RateLimitedException.class)
  public ResponseEntity<ProblemDetails> handleRateLimited(
      RateLimitedException ex, HttpServletRequest request) {
    String detail = ex.getMessage() == null ? ex.errorCode().defaultTitle() : ex.getMessage();
    ProblemDetails body = build(ex.errorCode(), ex.status(), detail, request.getRequestURI());
    return ResponseEntity.status(ex.status())
        .header("Retry-After", String.valueOf(ex.retryAfterSeconds()))
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(body);
  }

  @ExceptionHandler(AwapException.class)
  public ResponseEntity<ProblemDetails> handleAwapException(
      AwapException ex, HttpServletRequest request) {
    String detail = ex.getMessage() == null ? ex.errorCode().defaultTitle() : ex.getMessage();
    ProblemDetails body = build(ex.errorCode(), ex.status(), detail, request.getRequestURI());
    return ResponseEntity.status(ex.status())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(body);
  }

  /**
   * Field-level business validation (issue #422 / WP-29).
   *
   * <p>Same problem shape as bean validation so a client handles both the same way.
   */
  @ExceptionHandler(AwapValidationException.class)
  public ResponseEntity<ProblemDetails> handleAwapValidation(
      AwapValidationException ex, HttpServletRequest request) {
    String detail = ex.getMessage() == null ? ex.errorCode().defaultTitle() : ex.getMessage();
    ProblemDetails body =
        build(ex.errorCode(), ex.status(), detail, request.getRequestURI(), ex.errors());
    return ResponseEntity.status(ex.status())
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(body);
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<ProblemDetails> handleValidation(
      MethodArgumentNotValidException ex, HttpServletRequest request) {
    List<ProblemDetails.FieldViolation> errors =
        ex.getBindingResult().getFieldErrors().stream()
            .map(
                error ->
                    new ProblemDetails.FieldViolation(
                        error.getField(),
                        messageOf(error.getDefaultMessage()),
                        error.getCode() == null
                            ? ErrorCode.VALIDATION_FAILED.code()
                            : error.getCode()))
            .sorted(fieldViolationComparator())
            .limit(MAX_FIELD_ERRORS)
            .toList();
    ProblemDetails body =
        build(
            ErrorCode.VALIDATION_FAILED,
            HttpStatus.BAD_REQUEST,
            validationDetail(distinctFields(errors)),
            request.getRequestURI(),
            errors);
    return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
  }

  /**
   * Maps method-level bean validation ({@code @Validated} controllers) to the same problem shape.
   *
   * <p>Without this handler a {@link ConstraintViolationException} fell through to the generic 500
   * handler, so a client could not tell a validation failure from a server fault (issue #428).
   */
  @ExceptionHandler(ConstraintViolationException.class)
  public ResponseEntity<ProblemDetails> handleConstraintViolation(
      ConstraintViolationException ex, HttpServletRequest request) {
    List<ProblemDetails.FieldViolation> errors =
        ex.getConstraintViolations().stream()
            .map(GlobalExceptionHandler::toFieldViolation)
            .sorted(fieldViolationComparator())
            .limit(MAX_FIELD_ERRORS)
            .toList();
    ProblemDetails body =
        build(
            ErrorCode.VALIDATION_FAILED,
            HttpStatus.BAD_REQUEST,
            validationDetail(distinctFields(errors)),
            request.getRequestURI(),
            errors);
    return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
  }

  private static ProblemDetails.FieldViolation toFieldViolation(ConstraintViolation<?> violation) {
    return new ProblemDetails.FieldViolation(
        violation.getPropertyPath().toString(),
        messageOf(violation.getMessage()),
        violation.getConstraintDescriptor().getAnnotation().annotationType().getSimpleName());
  }

  private static String messageOf(String message) {
    return message == null || message.isBlank() ? "Invalid value." : message;
  }

  /** Human-readable count kept language-free; the rejected values are never echoed. */
  private static String validationDetail(long count) {
    return count == 1 ? "1 field is invalid." : count + " fields are invalid.";
  }

  private static long distinctFields(List<ProblemDetails.FieldViolation> errors) {
    return errors.stream().map(ProblemDetails.FieldViolation::field).distinct().count();
  }

  private static Comparator<ProblemDetails.FieldViolation> fieldViolationComparator() {
    return Comparator.comparing(ProblemDetails.FieldViolation::field)
        .thenComparing(
            ProblemDetails.FieldViolation::message,
            Comparator.nullsFirst(Comparator.naturalOrder()));
  }

  /**
   * Maps malformed or unparsable request bodies (for example an unknown enum constant) to a 400
   * instead of letting them fall through to the generic 500 handler.
   */
  @ExceptionHandler(HttpMessageNotReadableException.class)
  public ResponseEntity<ProblemDetails> handleUnreadableMessage(
      HttpMessageNotReadableException ex, HttpServletRequest request) {
    ProblemDetails body =
        build(
            ErrorCode.VALIDATION_FAILED,
            HttpStatus.BAD_REQUEST,
            "Request body is malformed or contains an unsupported value.",
            request.getRequestURI());
    return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<ProblemDetails> handleGeneric(Exception ex, HttpServletRequest request) {
    LOGGER.error("Unhandled exception for {}", request.getRequestURI(), ex);
    ProblemDetails body =
        build(
            ErrorCode.GENERIC_INTERNAL_ERROR,
            HttpStatus.INTERNAL_SERVER_ERROR,
            "An unexpected error occurred.",
            request.getRequestURI());
    return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(body);
  }

  /**
   * Maps a database integrity violation (for example the loser of a concurrent unique-constraint
   * race) to a {@code 409} with a generic message. The database message is never exposed: it can
   * contain column names and values (issue #411).
   */
  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<ProblemDetails> handleIntegrityViolation(
      DataIntegrityViolationException ex, HttpServletRequest request) {
    Throwable cause = ex.getMostSpecificCause();
    LOGGER.warn("Integrity violation on {}: {}", request.getRequestURI(), cause.getMessage(), ex);
    ProblemDetails body =
        build(
            ErrorCode.RESOURCE_CONFLICT,
            HttpStatus.CONFLICT,
            "The request conflicts with existing data.",
            request.getRequestURI());
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .body(body);
  }

  private ProblemDetails build(ErrorCode code, HttpStatus status, String detail, String instance) {
    return build(code, status, detail, instance, null);
  }

  private ProblemDetails build(
      ErrorCode code,
      HttpStatus status,
      String detail,
      String instance,
      List<ProblemDetails.FieldViolation> errors) {
    return new ProblemDetails(
        URI.create("https://awap.dev/errors/" + code.code()),
        code.defaultTitle(),
        status.value(),
        detail,
        URI.create(instance),
        code.code(),
        Instant.now(),
        errors);
  }
}
