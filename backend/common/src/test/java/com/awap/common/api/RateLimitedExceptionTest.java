package com.awap.common.api;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** The {@code 429} contract of issue #424. */
class RateLimitedExceptionTest {

  @Test
  void carriesTheRetryAfterHeaderAndTheProblemBody() {
    RateLimitedException exception =
        new RateLimitedException(ErrorCode.TENANT_SIGNUP_RATE_LIMITED, "Too many attempts.", 60);

    ResponseEntity<ProblemDetails> response =
        new GlobalExceptionHandler()
            .handleRateLimited(
                exception, new MockHttpServletRequest("POST", "/api/v1/tenants"));

    assertThat(response.getStatusCode().value()).isEqualTo(429);
    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("60");
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().detail()).isEqualTo("Too many attempts.");
    assertThat(response.getBody().code()).isEqualTo("AWAP-IDN-0018");
    assertThat(exception.retryAfterSeconds()).isEqualTo(60);
  }

  @Test
  void aShortRetryAfterIsClampedAndAMissingMessageFallsBackToTheCodeTitle() {
    RateLimitedException exception =
        new RateLimitedException(ErrorCode.TENANT_SIGNUP_RATE_LIMITED, null, 0);

    ResponseEntity<ProblemDetails> response =
        new GlobalExceptionHandler()
            .handleRateLimited(exception, new MockHttpServletRequest("POST", "/api/v1/tenants"));

    assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
    assertThat(response.getBody()).isNotNull();
    assertThat(response.getBody().detail())
        .isEqualTo(ErrorCode.TENANT_SIGNUP_RATE_LIMITED.defaultTitle());
  }
}
