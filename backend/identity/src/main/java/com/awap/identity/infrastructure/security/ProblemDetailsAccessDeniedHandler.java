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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * Returns an RFC 7807 Problem Details body when the security filter chain denies an authenticated
 * request. Method-security denials continue to be handled by {@link SecurityExceptionHandler}.
 */
public class ProblemDetailsAccessDeniedHandler implements AccessDeniedHandler {

  private final ObjectMapper objectMapper;

  public ProblemDetailsAccessDeniedHandler(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper.copy().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
  }

  @Override
  public void handle(
      HttpServletRequest request,
      HttpServletResponse response,
      AccessDeniedException accessDeniedException)
      throws IOException {
    ProblemDetails body =
        new ProblemDetails(
            URI.create("https://awap.dev/errors/" + ErrorCode.FORBIDDEN.code()),
            ErrorCode.FORBIDDEN.defaultTitle(),
            HttpStatus.FORBIDDEN.value(),
            "Access denied.",
            URI.create(request.getRequestURI()),
            ErrorCode.FORBIDDEN.code(),
            Instant.now());
    byte[] payload;
    try {
      payload = objectMapper.writeValueAsBytes(body);
    } catch (IOException | RuntimeException ex) {
      response.setStatus(HttpStatus.FORBIDDEN.value());
      return;
    }
    response.setStatus(HttpStatus.FORBIDDEN.value());
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    response.getOutputStream().write(payload);
  }
}
