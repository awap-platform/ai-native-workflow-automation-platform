package com.awap.notification.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared transport for chat channels that receive a message through a tenant-scoped incoming
 * webhook URL (Slack, Microsoft Teams).
 *
 * <p>The recipient itself is the webhook URL. The URL is validated against a strict host allowlist
 * before any call, so the adapter cannot be turned into an SSRF primitive. Redirects are never
 * followed. One bounded POST is made per attempt; the retry classification is the same as the other
 * HTTP providers, so failures land in the normal retry scheduler and DLQ.
 */
abstract class IncomingWebhookAdapter implements NotificationChannelAdapter {

  private static final Logger log = LoggerFactory.getLogger(IncomingWebhookAdapter.class);

  protected final ObjectMapper objectMapper;

  private final String providerName;
  private final boolean enabled;
  private final Duration timeout;
  private final HttpClient httpClient;

  IncomingWebhookAdapter(
      String providerName,
      boolean enabled,
      long timeoutMs,
      ObjectMapper objectMapper,
      HttpClient httpClient) {
    this.providerName = providerName;
    this.enabled = enabled;
    this.timeout = Duration.ofMillis(Math.max(timeoutMs, 1L));
    this.objectMapper = objectMapper;
    this.httpClient = httpClient;
  }

  @Override
  public String dispatch(NotificationMessage message) {
    URI target = webhookTarget(message);
    if (!enabled) {
      log.info(
          "{} transport disabled -> tenant={} bytes={}",
          providerName,
          message.tenantId(),
          message.body().length());
      return null;
    }
    HttpRequest request =
        HttpRequest.newBuilder(target)
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    payload(message).toString(), StandardCharsets.UTF_8))
            .build();
    try {
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      if (response.statusCode() >= 200 && response.statusCode() < 300) {
        NotificationDeliveryException rejected = validateAccepted(response.body());
        if (rejected != null) {
          throw rejected;
        }
        return providerMessageId(response.body());
      }
      throw HttpProviderAdapter.classify(providerName, response.statusCode(), response.body());
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw NotificationDeliveryException.retryable(
          providerName + "_INTERRUPTED", providerName + " request was interrupted.");
    } catch (IOException ex) {
      throw NotificationDeliveryException.retryable(
          providerName + "_IO", providerName + " request failed: " + ex.getClass().getSimpleName());
    }
  }

  /** The webhook URL carrying the destination; validated by {@link NotificationRecipients}. */
  URI webhookTarget(NotificationMessage message) {
    NotificationRecipients.validate(message);
    return URI.create(message.recipient().trim());
  }

  /** Chat-specific JSON body. */
  protected abstract ObjectNode payload(NotificationMessage message);

  /** Returns a delivery exception when a 2xx body still reports an application-level failure. */
  protected NotificationDeliveryException validateAccepted(String body) {
    return null;
  }

  /** Provider id stored on the delivery row, or {@code null} when the provider returns none. */
  protected String providerMessageId(String body) {
    return null;
  }
}
