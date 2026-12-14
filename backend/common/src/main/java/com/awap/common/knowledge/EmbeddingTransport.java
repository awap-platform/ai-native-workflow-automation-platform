package com.awap.common.knowledge;

import java.io.IOException;
import java.time.Duration;

/** Transport seam for the HTTP embedding provider so tests can capture the exact payload. */
public interface EmbeddingTransport {

  Response post(String url, String apiKey, String body, Duration timeout)
      throws IOException, InterruptedException;

  /** HTTP status and body returned by the embedding provider. */
  record Response(int status, String body) {}
}
