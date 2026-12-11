package com.awap.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.awap.identity.domain.Role;
import com.awap.identity.infrastructure.security.JwtService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Proves the deployed actuator matrix over HTTP, not only in YAML (issue 528).
 *
 * <p>Issue 427 pinned the matrix in {@code application-prod.yml}. That proves the configuration,
 * not the behaviour: a {@code WebEndpointDiscoverer} customisation, a security filter or a profile
 * merge could still expose {@code /actuator/env}. This test boots the application with the shipped
 * prod actuator values, authenticates as an operator and requires both the discovery index and
 * every direct request to agree with the matrix; a failure names the endpoint and the profile.
 */
@SpringBootTest(
    classes = com.awap.identity.IdentityApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ActuatorExposureITest {

  private static final String PROFILE = "prod";

  /** Exactly what a deployed profile may discover: the aggregate health, info and metrics. */
  private static final Set<String> DEPLOYED_LINKS =
      Set.of("self", "health", "health-path", "info", "prometheus");

  private static final List<String> DETAIL_RICH_ENDPOINTS =
      List.of("env", "httpexchanges", "beans", "configprops", "threaddump", "heapdump");

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  @Autowired private ObjectMapper objectMapper;
  @Autowired private JwtService jwtService;
  @LocalServerPort private int port;

  private String bearerToken;

  @BeforeEach
  void mintAnOperatorToken() {
    // The security chain answers before the dispatcher, so an anonymous call to a non-exposed
    // endpoint is a 401. Authenticating is what makes the response about the endpoint itself.
    bearerToken =
        "Bearer "
            + jwtService.generateAccessToken(
                UUID.randomUUID(), UUID.randomUUID(), "operator@awap.test", Role.SYSTEM_ADMIN);
  }

  @DynamicPropertySource
  static void shippedProdMatrix(DynamicPropertyRegistry registry) throws IOException {
    Map<String, String> matrix =
        ShippedProfileProperties.actuatorMatrix(List.of("application.yml", "application-prod.yml"));
    matrix.forEach((key, value) -> registry.add(key, () -> value));
  }

  private HttpResponse<String> send(String path, String authorization)
      throws IOException, InterruptedException {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
    if (authorization != null) {
      builder.header("Authorization", authorization);
    }
    return CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static List<String> links(JsonNode body) {
    List<String> names = new ArrayList<>();
    body.path("_links").fieldNames().forEachRemaining(names::add);
    return names;
  }

  @Test
  void healthIsUpAndCarriesNoComponentDetail() throws Exception {
    HttpResponse<String> response = send("/actuator/health", null);

    assertThat(response.statusCode()).as("profile %s must serve health", PROFILE).isEqualTo(200);
    JsonNode body = objectMapper.readTree(response.body());
    assertThat(body.path("status").asText()).isEqualTo("UP");
    assertThat(body.has("components"))
        .as("profile %s must not publish health components (show-components/show-details)", PROFILE)
        .isFalse();
  }

  @Test
  void infoIsExposedAsBuildMetadata() throws Exception {
    HttpResponse<String> response = send("/actuator/info", null);

    assertThat(response.statusCode()).isEqualTo(200);
  }

  @Test
  void prometheusIsNotReadableWithoutAuthentication() throws Exception {
    HttpResponse<String> response = send("/actuator/prometheus", null);

    assertThat(response.statusCode())
        .as("profile %s must gate /actuator/prometheus behind authentication", PROFILE)
        .isIn(401, 403);
  }

  @Test
  void prometheusIsDeniedEvenForAnAuthenticatedOperator() throws Exception {
    // Metrics are a machine surface, never a user-permission surface (issue 409).
    HttpResponse<String> response = send("/actuator/prometheus", bearerToken);

    assertThat(response.statusCode())
        .as("profile %s must deny /actuator/prometheus to a user token", PROFILE)
        .isIn(401, 403);
  }

  @Test
  void onlyTheDeployedEndpointsAreDiscoverable() throws Exception {
    HttpResponse<String> response = send("/actuator", bearerToken);

    assertThat(response.statusCode())
        .as("profile %s must serve the actuator index", PROFILE)
        .isEqualTo(200);
    List<String> discovered = links(objectMapper.readTree(response.body()));
    assertThat(discovered)
        .as("profile %s discovered an endpoint outside the matrix: %s", PROFILE, discovered)
        .containsExactlyInAnyOrderElementsOf(DEPLOYED_LINKS);
  }

  @Test
  void detailRichEndpointsAreNotServed() throws Exception {
    for (String endpoint : DETAIL_RICH_ENDPOINTS) {
      HttpResponse<String> anonymous = send("/actuator/" + endpoint, null);
      assertThat(anonymous.statusCode())
          .as(
              "profile %s served /actuator/%s to an anonymous caller (status %d)",
              PROFILE, endpoint, anonymous.statusCode())
          .isIn(401, 403, 404);

      HttpResponse<String> authenticated = send("/actuator/" + endpoint, bearerToken);
      assertThat(authenticated.statusCode())
          .as(
              "profile %s served /actuator/%s to an authenticated caller (status %d)",
              PROFILE, endpoint, authenticated.statusCode())
          .isNotEqualTo(200);
      assertThat(authenticated.body())
          .as("profile %s leaked detail from /actuator/%s", PROFILE, endpoint)
          .doesNotContain("java.home")
          .doesNotContain("systemProperties");
    }
  }
}
