package com.awap.common.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpInputMessage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

/** Verifies RFC 7807 Problem Details mapping for every handled exception type. */
class GlobalExceptionHandlerTest {

  private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

  @Test
  void mapsAwapExceptionToItsStatusAndCode() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/tasks");

    AwapException ex =
        new AwapException(ErrorCode.TASK_ACCESS_DENIED, HttpStatus.FORBIDDEN, "Not your task.");

    ResponseEntity<ProblemDetails> response = handler.handleAwapException(ex, request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.TASK_ACCESS_DENIED.code());
    assertThat(response.getBody().detail()).isEqualTo("Not your task.");
    assertThat(response.getBody().errors()).isNull();
  }

  @Test
  void convenienceConstructorOmitsFieldErrors() {
    ProblemDetails details =
        new ProblemDetails(
            URI.create("https://awap.dev/errors/AWAP-COMMON-0002"),
            ErrorCode.VALIDATION_FAILED.defaultTitle(),
            HttpStatus.BAD_REQUEST.value(),
            "One or more request fields are invalid.",
            URI.create("/api/v1/forms"),
            ErrorCode.VALIDATION_FAILED.code(),
            Instant.now());

    assertThat(details.errors()).isNull();
  }

  @Test
  void mapsValidationExceptionToBadRequest() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/forms");

    BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "form");
    bindingResult.addError(new FieldError("form", "email", "must be a well-formed email address"));
    bindingResult.addError(new FieldError("form", "name", "must not be blank"));
    bindingResult.addError(new FieldError("form", "name", "must be shorter than 10 characters"));
    MethodArgumentNotValidException ex = new MethodArgumentNotValidException(null, bindingResult);

    ResponseEntity<ProblemDetails> response = handler.handleValidation(ex, request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.VALIDATION_FAILED.code());
    assertThat(response.getBody().errors())
        .extracting(
            ProblemDetails.FieldViolation::field,
            ProblemDetails.FieldViolation::message,
            ProblemDetails.FieldViolation::code)
        .containsExactly(
            tuple(
                "email", "must be a well-formed email address", ErrorCode.VALIDATION_FAILED.code()),
            tuple("name", "must be shorter than 10 characters", ErrorCode.VALIDATION_FAILED.code()),
            tuple("name", "must not be blank", ErrorCode.VALIDATION_FAILED.code()));
  }

  @Test
  void mapsUnreadableBodyToBadRequest() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/organizations/positions/1/role");

    HttpMessageNotReadableException ex =
        new HttpMessageNotReadableException(
            "Cannot deserialize value of type Role", (HttpInputMessage) null);

    ResponseEntity<ProblemDetails> response = handler.handleUnreadableMessage(ex, request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.VALIDATION_FAILED.code());
    assertThat(response.getBody().detail()).doesNotContain("Cannot deserialize");
  }

  @Test
  void mapsGenericExceptionToInternalServerError() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/anything");

    ResponseEntity<ProblemDetails> response =
        handler.handleGeneric(new RuntimeException("boom"), request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.GENERIC_INTERNAL_ERROR.code());
  }

  @Test
  void mapsIntegrityViolationToConflictAndLogsTheConstraintWithoutLeakingIt() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/workflow-instances");

    DataIntegrityViolationException ex =
        new DataIntegrityViolationException(
            "could not execute statement; SQL [insert into workflow_instances (tenant_id,"
                + " idempotency_key) values (?, ?)] constraint [uq_workflow_instances_idempotency]");
    Logger logger = (Logger) LoggerFactory.getLogger(GlobalExceptionHandler.class);
    ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      ResponseEntity<ProblemDetails> response = handler.handleIntegrityViolation(ex, request);

      assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
      assertThat(response.getBody().code()).isEqualTo(ErrorCode.RESOURCE_CONFLICT.code());
      assertThat(response.getBody().detail())
          .isEqualTo("The request conflicts with existing data.");
      assertThat(response.getBody().detail()).doesNotContain("workflow_instances");
      assertThat(response.getBody().detail()).doesNotContain("uq_workflow_instances_idempotency");
    } finally {
      logger.detachAppender(appender);
    }

    assertThat(appender.list)
        .anySatisfy(
            event -> {
              assertThat(event.getLevel()).isEqualTo(Level.WARN);
              assertThat(event.getFormattedMessage())
                  .contains("/api/v1/workflow-instances")
                  .contains("uq_workflow_instances_idempotency");
            });
  }

  @Test
  void mapsIntegrityViolationWithNullCauseWithoutNpe() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/anything");

    DataIntegrityViolationException ex = new DataIntegrityViolationException("boom", null);

    ResponseEntity<ProblemDetails> response = handler.handleIntegrityViolation(ex, request);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.RESOURCE_CONFLICT.code());
    assertThat(response.getBody().detail()).isEqualTo("The request conflicts with existing data.");
  }
}
