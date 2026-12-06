package com.awap.identity.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * The actuator/logging matrix per Spring profile (issue #427).
 *
 * <p>Reads the YAML files instead of booting a context: the prod profile imports Vault material and
 * would drag a full application startup into a unit test. What matters here is the resolved
 * configuration a deployment would get.
 */
class ActuatorProfileMatrixTest {

  private static final List<String> DETAIL_RICH_ENDPOINTS =
      List.of("httpexchanges", "env", "beans", "configprops", "heapdump", "threaddump");

  /** Base plus one profile file, later file wins — the same precedence Spring applies. */
  private static Map<String, String> properties(String profileFile) throws IOException {
    Map<String, String> values = new HashMap<>();
    for (String file : List.of("application.yml", profileFile)) {
      // The test classpath has its own application.yml (H2 datasource), so read the shipped files
      // from the module directory instead of the classpath.
      FileSystemResource resource = new FileSystemResource("src/main/resources/" + file);
      for (PropertySource<?> source : new YamlPropertySourceLoader().load(file, resource)) {
        if (source.getSource() instanceof Map<?, ?> map) {
          flatten(values, "", map);
        }
      }
    }
    return values;
  }

  private static void flatten(Map<String, String> target, String prefix, Map<?, ?> source) {
    source.forEach(
        (key, value) -> {
          String name = prefix.isEmpty() ? String.valueOf(key) : prefix + "." + key;
          if (value instanceof Map<?, ?> nested) {
            flatten(target, name, nested);
          } else if (value != null) {
            target.put(name, String.valueOf(value));
          }
        });
  }

  private static String exposure(Map<String, String> properties) {
    return properties.get("management.endpoints.web.exposure.include");
  }

  @Test
  void theDevProfileKeepsTheHttpExchangesEndpointForTheLocalStack() throws IOException {
    Map<String, String> properties = properties("application-dev.yml");

    assertThat(exposure(properties)).contains("health", "info", "prometheus", "httpexchanges");
    assertThat(properties.get("management.endpoint.health.show-details"))
        .isEqualTo("${HEALTH_SHOW_DETAILS:never}");
    assertThat(properties.get("logging.level.com.awap")).isEqualTo("DEBUG");
  }

  @Test
  void theProdProfileExposesOnlyAggregateEndpoints() throws IOException {
    Map<String, String> properties = properties("application-prod.yml");

    assertThat(exposure(properties)).isEqualTo("health,info,prometheus");
    assertThat(properties.get("management.endpoint.health.show-details")).isEqualTo("never");
    assertThat(properties.get("management.endpoint.health.show-components")).isEqualTo("never");
    // The YAML keeps the placeholder; the default it falls back to is what matters.
    assertThat(properties.get("awap.metrics.public")).isEqualTo("${AWAP_METRICS_PUBLIC:false}");
    assertThat(properties.get("logging.level.com.awap")).isEqualTo("INFO");
  }

  @Test
  void theStagingProfileIsAsCoarseAsProd() throws IOException {
    Map<String, String> properties = properties("application-staging.yml");

    assertThat(exposure(properties)).isEqualTo("health,info,prometheus");
    assertThat(properties.get("management.endpoint.health.show-details")).isEqualTo("never");
    assertThat(properties.get("management.endpoint.health.show-components")).isEqualTo("never");
    assertThat(properties.get("logging.level.com.awap")).isEqualTo("INFO");
  }

  @Test
  void noDeployedProfileExposesADetailRichEndpoint() throws IOException {
    for (String profile : List.of("application-prod.yml", "application-staging.yml")) {
      assertThat(exposure(properties(profile)))
          .as(profile)
          .satisfies(
              include ->
                  assertThat(DETAIL_RICH_ENDPOINTS)
                      .as("%s must not expose any of %s", profile, DETAIL_RICH_ENDPOINTS)
                      .noneMatch(include::contains));
    }
  }

  @Test
  void readinessGroupNeverDependsOnALivenessOnlyProcessCheck() throws IOException {
    Map<String, String> properties = properties("application.yml");

    // Issue #406: liveness is a process check, readiness owns the dependencies.
    assertThat(properties.get("management.endpoint.health.group.liveness.include"))
        .isEqualTo("ping");
    assertThat(properties.get("management.endpoint.health.group.readiness.include"))
        .contains("db", "redis", "kafka", "outboxRelay", "aiLayer");
    assertThat(properties.get("management.endpoint.health.validate-group-membership"))
        .isEqualTo("false");
    assertThat(properties.get("management.endpoint.health.probes.enabled")).isEqualTo("true");
  }
}
