package com.awap.common.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

/**
 * Field-level validation responses (issue #428): the client can map every failure to a field, the
 * output is deterministic and bounded, method-level validation is handled, and no rejected value is
 * ever echoed.
 */
class FieldLevelValidationTest {

  private static final ValidatorFactory VALIDATOR_FACTORY =
      Validation.buildDefaultValidatorFactory();

  private static final Validator VALIDATOR = VALIDATOR_FACTORY.getValidator();

  private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

  private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

  @AfterAll
  static void closeFactory() {
    VALIDATOR_FACTORY.close();
  }

  @BeforeAll
  static void warmUp() {
    assertThat(VALIDATOR).isNotNull();
  }

  private static HttpServletRequest requestTo(String uri) {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn(uri);
    return request;
  }

  @Test
  void reportsTheConstraintAnnotationAsTheErrorCodeAndACountInTheDetail() {
    BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "form");
    bindingResult.addError(
        new FieldError(
            "form",
            "comment",
            "",
            false,
            new String[] {"Size"},
            null,
            "comment must be at most 2000 characters"));
    MethodArgumentNotValidException ex = new MethodArgumentNotValidException(null, bindingResult);

    ResponseEntity<ProblemDetails> response =
        handler.handleValidation(ex, requestTo("/api/v1/tasks/1/comments"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody().detail()).isEqualTo("1 field is invalid.");
    assertThat(response.getBody().errors())
        .extracting(
            ProblemDetails.FieldViolation::field,
            ProblemDetails.FieldViolation::message,
            ProblemDetails.FieldViolation::code)
        .containsExactly(tuple("comment", "comment must be at most 2000 characters", "Size"));
  }

  @Test
  void sortsAndCapsTheReportedFieldErrorsAtFifty() {
    BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "form");
    for (int i = 0; i < 100; i++) {
      bindingResult.addError(
          new FieldError(
              "form",
              String.format("field-%03d", 99 - i),
              null,
              false,
              new String[] {"Size"},
              null,
              "invalid"));
    }
    MethodArgumentNotValidException ex = new MethodArgumentNotValidException(null, bindingResult);

    ResponseEntity<ProblemDetails> response =
        handler.handleValidation(ex, requestTo("/api/v1/forms"));

    List<ProblemDetails.FieldViolation> errors = response.getBody().errors();
    assertThat(errors).hasSize(50);
    assertThat(errors.get(0).field()).isEqualTo("field-000");
    assertThat(errors.get(49).field()).isEqualTo("field-049");
    assertThat(response.getBody().detail()).isEqualTo("50 fields are invalid.");
  }

  @Test
  void mapsMethodLevelConstraintViolationsToBadRequestWithThePathAsField() {
    Set<jakarta.validation.ConstraintViolation<CommentPayload>> violations =
        VALIDATOR.validate(new CommentPayload("", null));
    assertThat(violations).hasSize(2);

    ResponseEntity<ProblemDetails> response =
        handler.handleConstraintViolation(
            new ConstraintViolationException(violations), requestTo("/api/v1/tasks/1/comments"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody().code()).isEqualTo(ErrorCode.VALIDATION_FAILED.code());
    assertThat(response.getBody().errors())
        .extracting(
            ProblemDetails.FieldViolation::field,
            ProblemDetails.FieldViolation::message,
            ProblemDetails.FieldViolation::code)
        .containsExactly(
            tuple("comment", "size must be between 1 and 2000", "Size"),
            tuple("name", "must not be blank", "NotBlank"));
  }

  @Test
  void neverEchoesARejectedSecretValue() throws Exception {
    String secret = "correct-horse-battery-staple";
    Set<jakarta.validation.ConstraintViolation<SecretPayload>> violations =
        VALIDATOR.validate(new SecretPayload(secret));
    assertThat(violations).isNotEmpty();

    ResponseEntity<ProblemDetails> response =
        handler.handleConstraintViolation(
            new ConstraintViolationException(violations), requestTo("/api/v1/auth/password"));

    String json = mapper.writeValueAsString(response.getBody());
    assertThat(json).doesNotContain(secret);
    assertThat(json).contains("password");
  }

  @Test
  void keepsAStaticMessageEvenWhenItContainsMarkupCharacters() {
    BeanPropertyBindingResult bindingResult = new BeanPropertyBindingResult(new Object(), "form");
    bindingResult.addError(
        new FieldError(
            "form",
            "name",
            null,
            false,
            new String[] {"NotBlank"},
            null,
            "name must not contain <script>alert(1)</script>"));
    MethodArgumentNotValidException ex = new MethodArgumentNotValidException(null, bindingResult);

    ResponseEntity<ProblemDetails> response =
        handler.handleValidation(ex, requestTo("/api/v1/forms"));

    assertThat(response.getBody().errors().get(0).message())
        .isEqualTo("name must not contain <script>alert(1)</script>");
  }

  static class CommentPayload {
    @Size(min = 1, max = 2000, message = "size must be between 1 and 2000")
    private final String comment;

    @NotBlank(message = "must not be blank")
    private final String name;

    CommentPayload(String comment, String name) {
      this.comment = comment;
      this.name = name;
    }
  }

  static class SecretPayload {
    @Size(min = 64, max = 128, message = "password must be at least 64 characters")
    private final String password;

    SecretPayload(String password) {
      this.password = password;
    }
  }
}
