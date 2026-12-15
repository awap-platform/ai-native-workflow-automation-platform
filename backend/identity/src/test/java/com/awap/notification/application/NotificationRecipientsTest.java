package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.notification.domain.NotificationChannel;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NotificationRecipientsTest {

  private static final UUID TENANT = UUID.randomUUID();

  @ParameterizedTest
  @ValueSource(strings = {"a@example.com", "first.last+tag@sub.example.co"})
  void acceptsValidEmailAddresses(String recipient) {
    assertThatCode(
            () -> NotificationRecipients.validate(TENANT, recipient, NotificationChannel.EMAIL))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "a@example",
        "a@",
        "@example.com",
        "not-an-email",
        "a@example.c",
        "a@@example.com",
        "a@example..com",
        "a b@example.com",
        "a@-example.com",
        "a@example-.com",
        "a@exa_mple.com",
        "a@example.c0m"
      })
  void rejectsMalformedEmailAddresses(String recipient) {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, recipient, NotificationChannel.EMAIL))
        .isInstanceOf(NotificationDeliveryException.class)
        .satisfies(
            ex -> {
              NotificationDeliveryException failure = (NotificationDeliveryException) ex;
              org.assertj.core.api.Assertions.assertThat(failure.getReason())
                  .isEqualTo("RECIPIENT_INVALID");
              org.assertj.core.api.Assertions.assertThat(failure.isPermanent()).isTrue();
            });
  }

  @Test
  void acceptsAnE164SmsNumber() {
    assertThatCode(
            () -> NotificationRecipients.validate(TENANT, "+905551234567", NotificationChannel.SMS))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsAnSmsNumberWithoutACountryCode() {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, "05551234567", NotificationChannel.SMS))
        .isInstanceOf(NotificationDeliveryException.class);
  }

  @Test
  void acceptsAPushDeviceToken() {
    assertThatCode(
            () ->
                NotificationRecipients.validate(
                    TENANT, "cJk3m9-abcdefghijklmnop_1234567890", NotificationChannel.PUSH))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsAShortPushToken() {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, "short", NotificationChannel.PUSH))
        .isInstanceOf(NotificationDeliveryException.class);
  }

  @Test
  void acceptsWebAndWebhookRecipientsVerbatim() {
    assertThatCode(() -> NotificationRecipients.validate(TENANT, "user-1", NotificationChannel.WEB))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> NotificationRecipients.validate(TENANT, "whatever", NotificationChannel.WEBHOOK))
        .doesNotThrowAnyException();
  }

  @Test
  void rejectsAMessageWithoutATenant() {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(null, "a@example.com", NotificationChannel.EMAIL))
        .isInstanceOf(NotificationDeliveryException.class)
        .hasMessageContaining("no tenant");
  }

  @Test
  void rejectsAnEmptyRecipient() {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, "  ", NotificationChannel.EMAIL))
        .isInstanceOf(NotificationDeliveryException.class)
        .hasMessageContaining("empty");
    assertThatThrownBy(() -> NotificationRecipients.validate(TENANT, null, NotificationChannel.SMS))
        .isInstanceOf(NotificationDeliveryException.class)
        .hasMessageContaining("empty");
  }

  @Test
  void rejectsAnAddressThatIsTooLong() {
    String recipient = "a".repeat(64) + "@" + "b".repeat(100) + "." + "c".repeat(100);

    assertThat(recipient.length()).isGreaterThan(254);
    assertThat(NotificationRecipients.isValidEmail(recipient)).isFalse();
  }

  @Test
  void rejectsOverlongLabelsAndLocalParts() {
    assertThat(NotificationRecipients.isValidEmail("a@" + "a".repeat(70) + ".com")).isFalse();
    assertThat(NotificationRecipients.isValidEmail("a".repeat(70) + "@example.com")).isFalse();
    assertThat(NotificationRecipients.isValidEmail("a@" + "a.".repeat(200) + "example.com"))
        .isFalse();
  }

  @Test
  void acceptsAHyphenatedLabelAndPlusAlias() {
    assertThat(NotificationRecipients.isValidEmail("first.last+tag@my-domain.example.co")).isTrue();
  }

  @Test
  void aHostileInputIsRejectedInLinearTime() {
    String hostile = "a@" + "a.".repeat(20_000) + "!";

    long startedNanos = System.nanoTime();
    assertThat(NotificationRecipients.isValidEmail(hostile)).isFalse();
    // Catastrophic backtracking would take minutes; the linear parser finishes immediately.
    org.assertj.core.api.Assertions.assertThat(System.nanoTime() - startedNanos)
        .isLessThan(2_000_000_000L);
  }

  @Test
  void validatesTheWholeMessage() {
    NotificationMessage message =
        NotificationMessage.of(TENANT, "a@example.com", NotificationChannel.EMAIL, "s", "b");
    assertThatCode(() -> NotificationRecipients.validate(message)).doesNotThrowAnyException();
  }

  @Test
  void acceptsSlackAndTeamsHttpsWebhookUrls() {
    assertThatCode(
            () ->
                NotificationRecipients.validate(
                    TENANT,
                    "https://hooks.slack.com/services/T000/B000/XXXX",
                    NotificationChannel.SLACK))
        .doesNotThrowAnyException();
    assertThatCode(
            () ->
                NotificationRecipients.validate(
                    TENANT,
                    "https://acme.webhook.office.com/webhookb2/abc",
                    NotificationChannel.TEAMS))
        .doesNotThrowAnyException();
    assertThatCode(
            () ->
                NotificationRecipients.validate(
                    TENANT,
                    "https://region.logic.azure.com/workflows/abc",
                    NotificationChannel.TEAMS))
        .doesNotThrowAnyException();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://hooks.slack.com/services/T/B/X",
        "https://evil-hooks.slack.com/services/x",
        "https://hooks.slack.com.evil.example/services/x",
        "https://user@hooks.slack.com/services/x",
        "https://hooks.slack.com:8443/services/x",
        "https://hooks.slack.com",
        "not a url",
        "https://[invalid/slack"
      })
  void rejectsSlackRecipientsOutsideTheAllowlist(String recipient) {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, recipient, NotificationChannel.SLACK))
        .isInstanceOf(NotificationDeliveryException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://acme.webhook.office.com/webhookb2/abc",
        "https://attacker.example/webhook",
        "https://acme.logic.azure.com.evil.example/x",
        "https://acme.webhook.office.com:444/x"
      })
  void rejectsTeamsRecipientsOutsideTheAllowlist(String recipient) {
    assertThatThrownBy(
            () -> NotificationRecipients.validate(TENANT, recipient, NotificationChannel.TEAMS))
        .isInstanceOf(NotificationDeliveryException.class);
  }
}
