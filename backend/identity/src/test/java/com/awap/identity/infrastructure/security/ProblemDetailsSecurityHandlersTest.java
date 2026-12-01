package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.InsufficientAuthenticationException;

/** Covers the serialization-failure fallback of the Problem Details security handlers. */
class ProblemDetailsSecurityHandlersTest {

  private static ObjectMapper failingObjectMapper() throws Exception {
    ObjectMapper source = mock(ObjectMapper.class);
    ObjectMapper failing = mock(ObjectMapper.class);
    when(source.copy()).thenReturn(failing);
    when(failing.writeValueAsBytes(any())).thenThrow(new RuntimeException("boom"));
    return source;
  }

  @Test
  void authenticationEntryPointFallsBackToBare401() throws Exception {
    ProblemDetailsAuthenticationEntryPoint entryPoint =
        new ProblemDetailsAuthenticationEntryPoint(failingObjectMapper());
    MockHttpServletResponse response = new MockHttpServletResponse();

    entryPoint.commence(
        new MockHttpServletRequest("GET", "/api/v1/tasks"),
        response,
        new InsufficientAuthenticationException("missing"));

    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getContentAsString()).isEmpty();
  }

  @Test
  void accessDeniedHandlerFallsBackToBare403() throws Exception {
    ProblemDetailsAccessDeniedHandler handler =
        new ProblemDetailsAccessDeniedHandler(failingObjectMapper());
    MockHttpServletResponse response = new MockHttpServletResponse();

    handler.handle(
        new MockHttpServletRequest("GET", "/api/v1/tasks"),
        response,
        new AccessDeniedException("denied"));

    assertThat(response.getStatus()).isEqualTo(403);
    assertThat(response.getContentAsString()).isEmpty();
  }
}
