package com.awap.common.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

/** Field-level business validation reaches the client as RFC 7807 errors[] (issue #422). */
class AwapValidationExceptionTest {

  @Test
  void exposesItsFieldViolations() {
    List<ProblemDetails.FieldViolation> errors =
        List.of(new ProblemDetails.FieldViolation("password", "too short", "password.too_short"));
    AwapValidationException exception = new AwapValidationException("weak", errors);

    assertThat(exception.errors()).containsExactlyElementsOf(errors);
    assertThat(exception.status().value()).isEqualTo(400);
    assertThat(exception.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(exception.getMessage()).isEqualTo("weak");
  }

  @Test
  void theHandlerRendersTheViolations() {
    List<ProblemDetails.FieldViolation> errors =
        List.of(new ProblemDetails.FieldViolation("password", "too short", "password.too_short"));
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/tenants");

    ResponseEntity<ProblemDetails> response =
        new GlobalExceptionHandler()
            .handleAwapValidation(new AwapValidationException("weak", errors), request);

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(response.getHeaders().getContentType())
        .isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().errors()).containsExactlyElementsOf(errors);
  }

  @Test
  void theHandlerFallsBackToTheCodeTitleWithoutADetail() {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn("/api/v1/tenants");

    ResponseEntity<ProblemDetails> response =
        new GlobalExceptionHandler()
            .handleAwapValidation(new AwapValidationException(null, List.of()), request);

    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().detail()).isEqualTo(ErrorCode.VALIDATION_FAILED.defaultTitle());
  }
}
