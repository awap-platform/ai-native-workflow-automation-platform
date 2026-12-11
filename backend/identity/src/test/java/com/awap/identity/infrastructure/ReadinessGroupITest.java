package com.awap.identity.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * Proves the readiness group names real contributors and that the probes stay safe (issue 527).
 *
 * <p>The membership assertion is what a typo fails: a renamed or misspelled contributor is neither
 * resolved by the registry nor part of the documented optional set, so this test goes red instead
 * of leaving a silently unchecked dependency in production.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    // The test classpath ships its own application.yml, which replaces the shipped one; the group
    // and
    // the membership flag are therefore declared here.
    // `theShippedGroupListsEveryDocumentedContributor`
    // keeps the two in step.
    properties = {
      "management.endpoint.health.group.readiness.include=db,redis,kafka,outboxRelay,aiLayer",
      "management.endpoint.health.validate-group-membership=false"
    })
class ReadinessGroupITest {

  /** The group definition documented next to the actuator matrix (issue 427). */
  private static final List<String> DOCUMENTED_GROUP =
      List.of("db", "redis", "kafka", "outboxRelay", "aiLayer");

  /**
   * Contributors a test or a minimal stack may legitimately not register: the Redis health
   * contributor is disabled by the test profile, Kafka has no broker, and the AI layer indicator is
   * {@code @ConditionalOnProperty(awap.ai.layer.enabled=true)}.
   */
  private static final Set<String> OPTIONAL_WHEN_ABSENT = Set.of("redis", "kafka", "aiLayer");

  private static final HttpClient CLIENT = HttpClient.newHttpClient();

  @Autowired private ReadinessGroupReporter reporter;
  @Autowired private ObjectMapper objectMapper;
  @LocalServerPort private int port;

  /**
   * The shipped YAML is the source of truth for the group, so the test reads it the way Spring
   * does.
   */
  private static String shippedReadinessGroup() throws IOException {
    FileSystemResource resource = new FileSystemResource("src/main/resources/application.yml");
    for (PropertySource<?> source :
        new YamlPropertySourceLoader().load("application.yml", resource)) {
      Object value = source.getProperty("management.endpoint.health.group.readiness.include");
      if (value != null) {
        return String.valueOf(value);
      }
    }
    return null;
  }

  private HttpResponse<String> probe(String path) throws IOException, InterruptedException {
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
    return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
  }

  @Test
  void theShippedGroupListsEveryDocumentedContributor() throws IOException {
    assertThat(ReadinessGroupReporter.parse(shippedReadinessGroup()))
        .containsExactlyElementsOf(DOCUMENTED_GROUP);
  }

  @Test
  void everyConfiguredMemberResolvesOrIsADocumentedOptionalIntegration() {
    ReadinessGroupReporter.Membership membership = reporter.resolve();

    assertThat(membership.resolved()).contains("db", "outboxRelay");
    assertThat(membership.resolved())
        .as("every resolved name must come from the configured group")
        .allMatch(DOCUMENTED_GROUP::contains);
    assertThat(membership.unresolved())
        .as("an unresolved name must be a documented optional integration, not a typo")
        .allMatch(OPTIONAL_WHEN_ABSENT::contains);
  }

  @Test
  void livenessStaysUpAndCarriesNoDependencyDetail() throws Exception {
    HttpResponse<String> response = probe("/actuator/health/liveness");

    assertThat(response.statusCode()).isEqualTo(200);
    JsonNode body = objectMapper.readTree(response.body());
    assertThat(body.path("status").asText()).isEqualTo("UP");
    assertThat(body.has("components")).isFalse();
  }

  @Test
  void readinessIsServedAndNeverLeaksComponentDetail() throws Exception {
    HttpResponse<String> response = probe("/actuator/health/readiness");

    assertThat(response.statusCode()).isIn(200, 503);
    JsonNode body = objectMapper.readTree(response.body());
    assertThat(body.has("status")).isTrue();
    assertThat(body.has("components")).isFalse();
  }
}
