package com.awap.common.knowledge;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/** Default JDK HTTP transport for an OpenAI-compatible embeddings endpoint. */
public class HttpEmbeddingTransport implements EmbeddingTransport {

  private final HttpClient httpClient;

  public HttpEmbeddingTransport(long connectTimeoutMs) {
    this(
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.max(1, connectTimeoutMs)))
            .build());
  }

  /** Visible for tests. */
  public HttpEmbeddingTransport(HttpClient httpClient) {
    this.httpClient = httpClient;
  }

  @Override
  public Response post(String url, String apiKey, String body, Duration timeout)
      throws IOException, InterruptedException {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (apiKey != null && !apiKey.isBlank()) {
      builder.header("Authorization", "Bearer " + apiKey);
    }
    HttpResponse<String> response =
        httpClient.send(
            builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    return new Response(response.statusCode(), response.body());
  }
}
