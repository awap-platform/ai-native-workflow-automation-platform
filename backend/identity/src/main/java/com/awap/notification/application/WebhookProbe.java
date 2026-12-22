package com.awap.notification.application;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.springframework.stereotype.Component;

/** Bounded, redirect-free webhook probe used by the chat destination test endpoint. */
public interface WebhookProbe {

  int probe(String webhookUrl);

  @Component
  class HttpWebhookProbe implements WebhookProbe {

    private final HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    @Override
    public int probe(String webhookUrl) {
      try {
        HttpRequest request =
            HttpRequest.newBuilder(URI.create(webhookUrl))
                .timeout(Duration.ofSeconds(3))
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"text\":\"AWAP connection test\"}", StandardCharsets.UTF_8))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return 0;
      } catch (Exception ex) {
        return 0;
      }
    }
  }
}
