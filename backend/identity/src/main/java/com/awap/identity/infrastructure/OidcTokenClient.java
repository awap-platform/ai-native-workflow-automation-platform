package com.awap.identity.infrastructure;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * OIDC authorization-code exchange with PKCE. The client secret is supplied by the caller from the
 * environment/Vault reference; it is never logged, never persisted and never echoed in an error.
 */
@Component
public class OidcTokenClient {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);

  private final ObjectMapper objectMapper;
  private final HttpClient httpClient;

  @Autowired
  public OidcTokenClient(ObjectMapper objectMapper) {
    this(
        objectMapper,
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
  }

  OidcTokenClient(ObjectMapper objectMapper, HttpClient httpClient) {
    this.objectMapper = objectMapper;
    this.httpClient = httpClient;
  }

  /** Exchanges the authorization code for an ID token and returns the raw compact JWT. */
  public String exchangeCode(
      String tokenEndpoint,
      String clientId,
      String clientSecret,
      String code,
      String redirectUri,
      String codeVerifier) {
    Map<String, String> form = new LinkedHashMap<>();
    form.put("grant_type", "authorization_code");
    form.put("code", code);
    form.put("redirect_uri", redirectUri);
    form.put("client_id", clientId);
    form.put("client_secret", clientSecret);
    form.put("code_verifier", codeVerifier);
    String body =
        form.entrySet().stream()
            .map(entry -> encode(entry.getKey()) + "=" + encode(entry.getValue()))
            .collect(Collectors.joining("&"));
    HttpRequest request;
    try {
      request =
          HttpRequest.newBuilder(URI.create(tokenEndpoint))
              .timeout(TIMEOUT)
              .header("Content-Type", "application/x-www-form-urlencoded")
              .header("Accept", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
              .build();
    } catch (IllegalArgumentException ex) {
      throw misconfigured("The OIDC token endpoint is not a valid URI.");
    }
    HttpResponse<String> response;
    try {
      response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw unavailable("The OIDC token request was interrupted.");
    } catch (IOException ex) {
      throw unavailable("The OIDC provider could not be reached: " + ex.getClass().getSimpleName());
    }
    if (response.statusCode() < 200 || response.statusCode() >= 300) {
      throw unavailable("The OIDC token endpoint returned HTTP " + response.statusCode() + ".");
    }
    try {
      JsonNode node = objectMapper.readTree(response.body());
      String idToken = node.path("id_token").asText("");
      if (idToken.isBlank()) {
        throw invalidToken("The OIDC token response did not include an id_token.");
      }
      return idToken;
    } catch (JsonProcessingException ex) {
      throw unavailable("The OIDC token response was not valid JSON.");
    }
  }

  private static String encode(String value) {
    return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
  }

  private static AwapException unavailable(String detail) {
    return new AwapException(ErrorCode.SSO_IDP_UNAVAILABLE, HttpStatus.BAD_GATEWAY, detail);
  }

  private static AwapException invalidToken(String detail) {
    return new AwapException(ErrorCode.SSO_TOKEN_INVALID, HttpStatus.BAD_GATEWAY, detail);
  }

  private static AwapException misconfigured(String detail) {
    return new AwapException(
        ErrorCode.SSO_PROVIDER_MISCONFIGURED, HttpStatus.INTERNAL_SERVER_ERROR, detail);
  }
}
