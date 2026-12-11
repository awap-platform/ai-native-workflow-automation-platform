package com.awap.identity;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

/**
 * Guards the shape of {@code application.yml}, not just its values (issue #534).
 *
 * <p>The audit settings were first added in the middle of the {@code notification} block, which
 * YAML accepted: every notification key from that line down became a child of {@code awap.audit},
 * the e-mail transport silently fell back to disabled, and only the browser journey noticed.
 * Parsing the file here and asserting both paths keeps that mistake from shipping again.
 */
class ApplicationYamlStructureTest {

  private static Map<String, Object> properties() throws Exception {
    List<PropertySource<?>> sources =
        new YamlPropertySourceLoader()
            // The test classpath carries its own application.yml for the H2 context, so the
            // production file is read from the project layout the build always has.
            .load("application", new FileSystemResource("src/main/resources/application.yml"));
    assertThat(sources).isNotEmpty();
    @SuppressWarnings("unchecked")
    Map<String, Object> map = (Map<String, Object>) sources.get(0).getSource();
    Map<String, Object> flat = new LinkedHashMap<>();
    flatten("", map, flat);
    return flat;
  }

  @SuppressWarnings("unchecked")
  private static void flatten(String prefix, Map<String, Object> source, Map<String, Object> out) {
    source.forEach(
        (key, value) -> {
          String path = prefix.isEmpty() ? key : prefix + "." + key;
          if (value instanceof Map<?, ?> nested) {
            flatten(path, (Map<String, Object>) nested, out);
          } else {
            out.put(path, value);
          }
        });
  }

  @Test
  void theAuditWindowIsSiblingsWithTheNotificationBlock() throws Exception {
    Map<String, Object> properties = properties();

    assertThat(properties).containsKey("awap.audit.platform-retention-days");
    assertThat(String.valueOf(properties.get("awap.audit.platform-retention-days")))
        .contains("AUDIT_PLATFORM_RETENTION_DAYS");
    assertThat(properties).doesNotContainKey("awap.audit.providers.email.enabled");
  }

  @Test
  void theEmailTransportStaysUnderNotification() throws Exception {
    Map<String, Object> properties = properties();

    assertThat(properties).containsKey("awap.notification.providers.email.enabled");
    assertThat(String.valueOf(properties.get("awap.notification.providers.email.enabled")))
        .contains("NOTIFICATION_EMAIL_ENABLED");
    assertThat(properties).containsKey("awap.notification.providers.email.host");
    assertThat(properties).containsKey("awap.notification.dedupe-window-seconds");
  }

  @Test
  void theNotificationRetentionWindowsAreUnchanged() throws Exception {
    Map<String, Object> properties = properties();

    assertThat(properties).containsKey("awap.notification.read-retention-days");
    assertThat(properties).containsKey("awap.notification.unread-retention-days");
  }
}
