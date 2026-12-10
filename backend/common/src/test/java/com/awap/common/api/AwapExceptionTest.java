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
  void keepsTheOriginalFailureAsTheCause() {
    IllegalStateException cause = new IllegalStateException("boom");

    AwapException exception =
        new AwapException(ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "detail", cause);

    assertThat(exception.errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(exception).hasMessage("detail").hasCause(cause);
  }
}
