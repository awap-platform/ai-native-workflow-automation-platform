package com.awap.notification.application;

import com.awap.notification.domain.NotificationChannel;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Microsoft Teams workflow-webhook transport. The recipient is the tenant's Teams webhook URL; the
 * body is an Adaptive Card so the subject and the rendered body stay readable in the channel.
 */
@Component
public class TeamsChannelAdapter extends IncomingWebhookAdapter {

  private static final String PROVIDER = "TEAMS";

  @Autowired
  public TeamsChannelAdapter(NotificationProviderProperties properties, ObjectMapper objectMapper) {
    this(
        properties.getTeams(),
        objectMapper,
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.max(properties.getTeams().getTimeoutMs(), 1L)))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build());
  }

  TeamsChannelAdapter(
      NotificationProviderProperties.Teams settings,
      ObjectMapper objectMapper,
      HttpClient httpClient) {
    super(PROVIDER, settings.isEnabled(), settings.getTimeoutMs(), objectMapper, httpClient);
  }

  @Override
  public NotificationChannel channel() {
    return NotificationChannel.TEAMS;
  }

  @Override
  protected ObjectNode payload(NotificationMessage message) {
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("type", "message");
    ArrayNode attachments = payload.putArray("attachments");
    ObjectNode attachment = attachments.addObject();
    attachment.put("contentType", "application/vnd.microsoft.card.adaptive");
    ObjectNode content = attachment.putObject("content");
    content.put("$schema", "http://adaptivecards.io/schemas/adaptive-card.json");
    content.put("type", "AdaptiveCard");
    content.put("version", "1.4");
    ArrayNode body = content.putArray("body");
    ObjectNode title = body.addObject();
    title.put("type", "TextBlock");
    title.put("weight", "Bolder");
    title.put("text", message.subject());
    ObjectNode text = body.addObject();
    text.put("type", "TextBlock");
    text.put("text", message.body());
    text.put("wrap", true);
    return payload;
  }
}
