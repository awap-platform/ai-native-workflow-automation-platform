package com.awap.notification.application;

import com.awap.notification.domain.NotificationChannel;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Slack incoming-webhook transport. The recipient is the tenant's Slack webhook URL ({@code
 * https://hooks.slack.com/services/...}); the body is the Slack message payload.
 *
 * <p>Slack answers application-level failures with HTTP 200 and {@code {"ok":false,"error":...}},
 * so an {@code ok:false} body is classified explicitly instead of being recorded as sent.
 */
@Component
public class SlackChannelAdapter extends IncomingWebhookAdapter {

  private static final String PROVIDER = "SLACK";

  @Autowired
  public SlackChannelAdapter(NotificationProviderProperties properties, ObjectMapper objectMapper) {
    this(
        properties.getSlack(),
        objectMapper,
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.max(properties.getSlack().getTimeoutMs(), 1L)))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
  }

  SlackChannelAdapter(
      NotificationProviderProperties.Slack settings,
      ObjectMapper objectMapper,
      HttpClient httpClient) {
    super(PROVIDER, settings.isEnabled(), settings.getTimeoutMs(), objectMapper, httpClient);
  }

  @Override
  public NotificationChannel channel() {
    return NotificationChannel.SLACK;
  }

  @Override
  protected ObjectNode payload(NotificationMessage message) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("text", message.subject() + "\n" + message.body());
    return payload;
  }

  @Override
  protected NotificationDeliveryException validateAccepted(String body) {
    JsonNode node = parse(body);
    if (node != null && node.has("ok") && !node.path("ok").asBoolean(true)) {
      String error = node.path("error").asText("unknown_error");
      if (error.toLowerCase(Locale.ROOT).contains("ratelimited")) {
        return NotificationDeliveryException.retryable(PROVIDER + "_RETRYABLE", "Slack throttled.");
      }
      return NotificationDeliveryException.permanent(
          PROVIDER + "_REJECTED", "Slack rejected the message: " + error);
    }
    return null;
  }

  @Override
  protected String providerMessageId(String body) {
    JsonNode node = parse(body);
    if (node == null || !node.hasNonNull("ts")) {
      return null;
    }
    String ts = node.path("ts").asText();
    return ts.isBlank() ? null : ts;
  }

  private JsonNode parse(String body) {
    if (body == null || body.isBlank()) {
      return null;
    }
    try {
      JsonNode node = objectMapper.readTree(body);
      return node != null && node.isObject() ? node : null;
    } catch (JsonProcessingException ex) {
      return null;
    }
  }
}
