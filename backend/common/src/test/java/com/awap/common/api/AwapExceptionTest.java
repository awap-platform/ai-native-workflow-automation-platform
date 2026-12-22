package com.awap.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** Verifies the error mapping carried by {@link AwapException}, including the cause chain. */
class AwapExceptionTest {

  @Test
  void carriesCodeStatusAndDetail() {
    AwapException exception =
        new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "detail");

    assertThat(exception.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(exception).hasMessage("detail").hasNoCause();
  }

  @Test
  void buildsStandardValidationConflictAndNotFoundFailures() {
    assertThat(AwapException.validation("bad").errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(AwapException.validation("bad").status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(AwapException.conflict("race").errorCode()).isEqualTo(ErrorCode.RESOURCE_CONFLICT);
    assertThat(AwapException.conflict("race").status()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(AwapException.notFound("missing").errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    assertThat(AwapException.notFound("missing").status()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void keepsTheOriginalFailureAsTheCause() {
    IllegalStateException cause = new IllegalStateException("boom");

    AwapException exception =
        new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "detail", cause);

    assertThat(exception.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(exception).hasMessage("detail").hasCause(cause);
  }
}
