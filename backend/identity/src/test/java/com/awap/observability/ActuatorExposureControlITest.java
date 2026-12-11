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
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * The negative control for {@link ActuatorExposureITest} (issue 528).
 *
 * <p>"Not served" is only meaningful if the same request is served when the exposure list contains
 * the endpoint. This context deliberately exposes {@code env}, the endpoint the deployed profile
 * must never expose, and requires it to answer 200 and to appear in the discovery index. If the
 * prod assertion ever passes because the actuator is broken, this control fails and says so.
 */
@SpringBootTest(
    classes = com.awap.identity.IdentityApplication.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "management.endpoints.web.exposure.include=health,info,env",
      "management.endpoint.env.enabled=true"
    })
class ActuatorExposureControlITest {

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  @Autowired private JwtService jwtService;
  @Autowired private ObjectMapper objectMapper;
  @LocalServerPort private int port;

  private String bearerToken;

  @BeforeEach
  void mintAnOperatorToken() {
    bearerToken =
        "Bearer "
            + jwtService.generateAccessToken(
                UUID.randomUUID(), UUID.randomUUID(), "operator@awap.test", Role.SYSTEM_ADMIN);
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

  @Test
  void aDeliberatelyExposedEndpointIsServed() throws Exception {
    HttpResponse<String> response = send("/actuator/env", bearerToken);

    assertThat(response.statusCode())
        .as("with env exposed the request must succeed, so the prod assertion proves absence")
        .isEqualTo(200);
  }

  @Test
  void aDeliberatelyExposedEndpointAppearsInTheIndex() throws Exception {
    HttpResponse<String> response = send("/actuator", bearerToken);
    assertThat(response.statusCode()).isEqualTo(200);

    JsonNode body = objectMapper.readTree(response.body());
    assertThat(body.path("_links").has("env"))
        .as("the index must advertise env when it is exposed, so the prod index proves absence")
        .isTrue();
  }
}
