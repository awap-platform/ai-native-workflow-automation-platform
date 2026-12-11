package com.awap.observability;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * Reads the actuator matrix out of the shipped YAML files (issue 528).
 *
 * <p>The test classpath carries its own {@code application.yml}, so a {@code @SpringBootTest} would
 * otherwise see neither the base nor the profile file. Rebinding the shipped values keeps the HTTP
 * assertions honest: they are driven by what a deployment actually gets, not by a copy of the table
 * inside the test.
 */
final class ShippedProfileProperties {

  private ShippedProfileProperties() {}

  /** Flattens the files in order — later files win, exactly like Spring's profile precedence. */
  static Map<String, String> load(List<String> files) throws IOException {
    Map<String, String> values = new LinkedHashMap<>();
    for (String file : files) {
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

  /** Only the actuator and metrics surface; the rest of the profile needs real infrastructure. */
  static Map<String, String> actuatorMatrix(List<String> files) throws IOException {
    Map<String, String> matrix = new LinkedHashMap<>();
    load(files)
        .forEach(
            (key, value) -> {
              if (key.startsWith("management.") || key.equals("awap.metrics.public")) {
                matrix.put(key, value);
              }
            });
    return matrix;
  }
}
