package com.awap.identity.infrastructure.security;

import com.awap.common.api.ErrorCode;
import com.awap.common.api.ProblemDetails;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * Returns an RFC 7807 Problem Details body for unauthenticated requests.
 *
 * <p>The contract documents {@code ProblemDetails} on the {@code 401} responses, so the entry point
 * writes the same body shape as the controller exception handlers instead of an empty response.
 */
public class ProblemDetailsAuthenticationEntryPoint implements AuthenticationEntryPoint {

  private final ObjectMapper objectMapper;

  public ProblemDetailsAuthenticationEntryPoint(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  }

  @Override
  public void commence(
      HttpServletRequest request,
      HttpServletResponse response,
      AuthenticationException authException)
      throws IOException {
    ProblemDetails body =
        new ProblemDetails(
            URI.create("https://awap.dev/errors/" + ErrorCode.UNAUTHORIZED.code()),
            ErrorCode.UNAUTHORIZED.defaultTitle(),
            HttpStatus.UNAUTHORIZED.value(),
            "Authentication is required.",
            URI.create(request.getRequestURI()),
            ErrorCode.UNAUTHORIZED.code(),
            Instant.now());
    write(response, body);
  }

  private void write(HttpServletResponse response, ProblemDetails body) throws IOException {
    byte[] payload;
    try {
      payload = objectMapper.writeValueAsBytes(body);
    } catch (IOException | RuntimeException ex) {
      response.setStatus(HttpStatus.UNAUTHORIZED.value());
      return;
    }
    response.setStatus(HttpStatus.UNAUTHORIZED.value());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    response.getOutputStream().write(payload);
  }
}
