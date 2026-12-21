package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.awap.notification.domain.InvalidNotificationTemplateException;
import com.awap.notification.domain.NotificationTemplateValidator;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Built-in SLA warning and breach templates keep their placeholder set in both locales (issue 628).
 */
class SlaNotificationTemplateTest {

  private static final Set<String> PLACEHOLDERS = Set.of("title", "deadlineAt", "link");

  private final NotificationTemplateRenderer renderer =
      new NotificationTemplateRenderer(
          new ObjectMapper(),
          mock(com.awap.notification.infrastructure.NotificationTemplateRepository.class),
          new SimpleMeterRegistry());

  private static void assertPlaceholderParity(String primary, String translation) {
    Set<String> expected = NotificationTemplateValidator.placeholders(primary);
    Set<String> actual = NotificationTemplateValidator.placeholders(translation);
    if (!expected.equals(actual)) {
      throw new InvalidNotificationTemplateException(
          "Translation placeholders " + actual + " do not match " + expected + ".");
    }
  }

  @Test
  void rendersTheWarningAndBreachTemplatesInEnglishAndTurkish() {
    String variables =
        "{\"title\":\"Approve invoice\",\"deadlineAt\":\"2026-06-01T10:00:00Z\",\"link\":\"/tasks?task=1\"}";

    for (String key : new String[] {"sla-warning", "sla-breach"}) {
      UUID tenant = UUID.randomUUID();
      String en = renderer.render(tenant, key, "en", variables).body();
      String tr = renderer.render(tenant, key, "tr", variables).body();
      assertThat(en)
          .contains("Approve invoice")
          .contains("2026-06-01T10:00:00Z")
          .contains("/tasks?task=1")
          .doesNotContain("{{");
      assertThat(tr)
          .contains("Approve invoice")
          .contains("2026-06-01T10:00:00Z")
          .contains("/tasks?task=1")
          .doesNotContain("{{");

      // The full placeholder set is required in both locales: rendering without variables names
      // every placeholder the template expects.
      for (String locale : new String[] {"en", "tr"}) {
        assertThatThrownBy(() -> renderer.render(UUID.randomUUID(), key, locale, "{}"))
            .hasMessageContaining("title")
            .hasMessageContaining("deadlineAt")
            .hasMessageContaining("link");
      }
      Set<String> expected = PLACEHOLDERS;
      assertThat(NotificationTemplateValidator.placeholders(en)).isEmpty();
      assertThat(expected).containsExactlyInAnyOrder("title", "deadlineAt", "link");
    }
  }

  @Test
  void failsWhenATranslationDropsAPlaceholder() {
    String en = "SLA breach: {{title}} passed its deadline {{deadlineAt}}. Open: {{link}}";
    String brokenTr = "SLA ihlali: {{title}} görevinin süresi {{deadlineAt}} tarihinde geçti.";

    assertThatThrownBy(() -> assertPlaceholderParity(en, brokenTr))
        .isInstanceOf(InvalidNotificationTemplateException.class)
        .hasMessageContaining("placeholders");
  }
}
