package com.awap.common.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Learned embedding provider contract, budget, cache, breaker and fallback (issue 549). */
class HttpEmbeddingVectorizerResilienceTest {

  private static final UUID TENANT = UUID.fromString("00000000-0000-0000-0000-000000000001");
  private static final UUID OTHER_TENANT = UUID.fromString("00000000-0000-0000-0000-000000000002");
  private static final int DIMENSIONS = 16;

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ObjectMapper mapper = new ObjectMapper();
  private final KnowledgePiiRedactor redactor = new KnowledgePiiRedactor();
  private final AtomicLong clock = new AtomicLong(0);

  private HttpEmbeddingVectorizer.EmbeddingConfig config(
      long budget, Set<UUID> tenants, int maxAttempts, long backoffMs, long openMs, int threshold) {
    return new HttpEmbeddingVectorizer.EmbeddingConfig(
        "https://embed.example/v1/embeddings",
        "test-key",
        "embedding-model-v1",
        DIMENSIONS,
        2,
        maxAttempts,
        backoffMs,
        1_000,
        budget,
        tenants,
        8,
        threshold,
        openMs);
  }

  private HttpEmbeddingVectorizer provider(EmbeddingTransport transport) {
    return provider(config(100_000, Set.of(TENANT), 1, 0, 1_000, 3), transport, clock::get);
  }

  private HttpEmbeddingVectorizer provider(
      HttpEmbeddingVectorizer.EmbeddingConfig config,
      EmbeddingTransport transport,
      LongSupplier clockSupplier) {
    return new HttpEmbeddingVectorizer(
        config,
        registry,
        mapper,
        redactor,
        transport,
        new HashedBagOfWordsVectorizer(config.dimensions()),
        clockSupplier);
  }

  private static float[] vector(double... values) {
    float[] out = new float[DIMENSIONS];
    for (int index = 0; index < values.length; index += 1) {
      out[index] = (float) values[index];
    }
    return out;
  }

  private static String embeddingResponse(float[]... vectors) {
    StringBuilder body = new StringBuilder("{\"data\":[");
    for (int index = 0; index < vectors.length; index += 1) {
      if (index > 0) {
        body.append(',');
      }
      body.append("{\"index\":").append(index).append(",\"embedding\":[");
      for (int position = 0; position < vectors[index].length; position += 1) {
        if (position > 0) {
          body.append(',');
        }
        body.append(vectors[index][position]);
      }
      body.append("]}");
    }
    return body.append("]}").toString();
  }

  @Test
  void retriesTransientFailuresThenSucceeds() {
    AtomicInteger calls = new AtomicInteger();
    HttpEmbeddingVectorizer provider =
        provider(
            config(100_000, Set.of(TENANT), 2, 1, 1_000, 3),
            (url, apiKey, body, timeout) -> {
              if (calls.incrementAndGet() == 1) {
                throw new IOException("temporary");
              }
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(2)));
            },
            clock::get);

    float[] vector = provider.vectorize(TENANT, "retry text");

    assertThat(calls).hasValue(2);
    assertThat(vector).isEqualTo(vector(1));
    assertThat(
            registry
                .get("awap.knowledge.embedding.requests")
                .tag("outcome", "failure")
                .counter()
                .count())
        .isEqualTo(1.0);
    assertThat(
            registry
                .get("awap.knowledge.embedding.requests")
                .tag("outcome", "success")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void retryWithZeroBackoffSucceedsOnTheSecondAttempt() {
    AtomicInteger calls = new AtomicInteger();
    HttpEmbeddingVectorizer provider =
        provider(
            config(100_000, Set.of(TENANT), 2, 0, 1_000, 3),
            (url, apiKey, body, timeout) -> {
              if (calls.incrementAndGet() == 1) {
                return new EmbeddingTransport.Response(500, "down");
              }
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(1)));
            },
            clock::get);

    assertThat(provider.vectorize(TENANT, "retry text")).isEqualTo(vector(1));
    assertThat(calls).hasValue(2);
  }

  @Test
  void anInterruptedProviderCallPropagatesAndRestoresTheFlag() {
    HttpEmbeddingVectorizer provider =
        provider(
            (url, apiKey, body, timeout) -> {
              throw new InterruptedException("stop");
            });
    assertThatThrownBy(() -> provider.vectorize(TENANT, "text"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("interrupted");
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
    Thread.interrupted();
  }

  @Test
  void anInterruptedBackoffFallsBackWithoutThrowing() {
    HttpEmbeddingVectorizer provider =
        provider(
            config(100_000, Set.of(TENANT), 2, 10, 1_000, 3),
            (url, apiKey, body, timeout) -> new EmbeddingTransport.Response(500, "down"),
            clock::get);
    Thread.currentThread().interrupt();
    float[] vector;
    try {
      vector = provider.vectorize(TENANT, "text");
    } finally {
      Thread.interrupted();
    }
    assertThat(vector).isEqualTo(new HashedBagOfWordsVectorizer(DIMENSIONS).vectorize("text"));
    assertThat(
            registry
                .get("awap.knowledge.embedding.fallback")
                .tag("reason", "provider-error")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void malformedProviderResponsesFallBackToLexical() {
    List<String> badBodies =
        List.of(
            "not-json",
            "{\"data\":[]}",
            embeddingResponse(vector(1), vector(1)),
            "{\"data\":[{\"index\":5,\"embedding\":[1,0,0,0]}]}",
            "{\"data\":[{\"index\":0,\"embedding\":[1,0]}]}",
            "{\"data\":[{\"index\":0,\"embedding\":[\"x\",0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]}]}",
            "{\"data\":[{\"index\":0,\"embedding\":[1e400,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0]}]}",
            embeddingResponse(vector()));
    for (String body : badBodies) {
      HttpEmbeddingVectorizer provider =
          provider((url, apiKey, payload, timeout) -> new EmbeddingTransport.Response(200, body));
      assertThat(provider.vectorize(TENANT, "text"))
          .as(body)
          .isEqualTo(new HashedBagOfWordsVectorizer(DIMENSIONS).vectorize("text"));
    }
    assertThat(
            registry
                .get("awap.knowledge.embedding.fallback")
                .tag("reason", "provider-error")
                .counter()
                .count())
        .isEqualTo((double) badBodies.size());
  }

  @Test
  void invalidConstructorAndInputArgumentsFailClosed() {
    HttpEmbeddingVectorizer.EmbeddingConfig badDimensions =
        new HttpEmbeddingVectorizer.EmbeddingConfig(
            "https://embed.example/v1/embeddings",
            "key",
            "model",
            8,
            2,
            1,
            0,
            1_000,
            10,
            Set.of(TENANT),
            8,
            3,
            1_000);
    assertThatThrownBy(
            () ->
                new HttpEmbeddingVectorizer(
                    badDimensions,
                    registry,
                    mapper,
                    redactor,
                    (u, k, b, t) -> null,
                    new HashedBagOfWordsVectorizer(16),
                    clock::get))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("dimensions");
    assertThatThrownBy(
            () ->
                provider(
                    config(10, Set.of(TENANT), 0, 0, 1_000, 3), (u, k, b, t) -> null, clock::get))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("positive");
    HttpEmbeddingVectorizer.EmbeddingConfig mismatch =
        new HttpEmbeddingVectorizer.EmbeddingConfig(
            "https://embed.example/v1/embeddings",
            "key",
            "model",
            64,
            2,
            1,
            0,
            1_000,
            10,
            Set.of(TENANT),
            8,
            3,
            1_000);
    assertThatThrownBy(
            () ->
                new HttpEmbeddingVectorizer(
                    mismatch,
                    registry,
                    mapper,
                    redactor,
                    (u, k, b, t) -> null,
                    new HashedBagOfWordsVectorizer(32),
                    clock::get))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Fallback");
    HttpEmbeddingVectorizer provider =
        provider(config(10, Set.of(TENANT), 1, 0, 1_000, 3), (u, k, b, t) -> null, clock::get);
    assertThatThrownBy(() -> provider.vectorize(TENANT, " "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("blank");
    assertThatThrownBy(() -> provider.vectorizeBatch(TENANT, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("null");
    assertThatThrownBy(() -> provider.vectorizeBatch(TENANT, List.of("ok", " ")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("blank");
    assertThat(provider.vectorizeBatch(TENANT, List.of())).isEmpty();
  }

  @Test
  void configurationSelectsEachProviderAndValidatesTenantIds() {
    KnowledgeVectorizerConfiguration configuration = new KnowledgeVectorizerConfiguration();
    assertThat(
            configuration
                .textVectorizer(
                    HashedBagOfWordsVectorizer.ID,
                    64,
                    "",
                    "",
                    "m",
                    2,
                    1,
                    0,
                    500,
                    1_000,
                    "",
                    8,
                    2,
                    1_000,
                    500,
                    registry,
                    mapper,
                    redactor)
                .id())
        .isEqualTo(HashedBagOfWordsVectorizer.ID);
    TextVectorizer http =
        configuration.textVectorizer(
            HttpEmbeddingVectorizer.PROVIDER_ID,
            64,
            "https://embed.example/v1/embeddings",
            "",
            "embedding-model-v1",
            2,
            1,
            0,
            500,
            1_000,
            TENANT.toString(),
            8,
            2,
            1_000,
            500,
            registry,
            mapper,
            redactor);
    assertThat(http.id()).isEqualTo(HttpEmbeddingVectorizer.PROVIDER_ID);
    assertThatThrownBy(
            () ->
                configuration.textVectorizer(
                    "unknown-provider",
                    64,
                    "",
                    "",
                    "m",
                    2,
                    1,
                    0,
                    500,
                    1_000,
                    "",
                    8,
                    2,
                    1_000,
                    500,
                    registry,
                    mapper,
                    redactor))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Unknown awap.knowledge.retrieval.provider");
    assertThat(http.dimensions()).isEqualTo(64);
    assertThat(KnowledgeVectorizerConfiguration.parseTenants("")).isEmpty();
    assertThat(KnowledgeVectorizerConfiguration.parseTenants(TENANT + ", " + OTHER_TENANT))
        .containsExactlyInAnyOrder(TENANT, OTHER_TENANT);
    assertThatThrownBy(() -> KnowledgeVectorizerConfiguration.parseTenants("not-a-uuid"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("allowed-tenants");
  }

  @Test
  void httpTransportSendsJsonWithOptionalBearerToken() throws Exception {
    HttpClient http = mock(HttpClient.class);
    @SuppressWarnings("unchecked")
    HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(200);
    when(response.body()).thenReturn("{\"data\":[]}");
    doReturn(response).when(http).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
    HttpEmbeddingTransport transport = new HttpEmbeddingTransport(http);

    EmbeddingTransport.Response withKey =
        transport.post(
            "https://embed.example/v1/embeddings", "secret", "{}", Duration.ofSeconds(1));
    EmbeddingTransport.Response withoutKey =
        transport.post("https://embed.example/v1/embeddings", "", "{}", Duration.ofSeconds(1));

    assertThat(withKey.status()).isEqualTo(200);
    assertThat(withoutKey.body()).isEqualTo("{\"data\":[]}");
    ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
    org.mockito.Mockito.verify(http, org.mockito.Mockito.times(2))
        .send(request.capture(), any(HttpResponse.BodyHandler.class));
    assertThat(request.getAllValues().get(0).headers().firstValue("Authorization"))
        .contains("Bearer secret");
    assertThat(request.getAllValues().get(1).headers().firstValue("Authorization")).isEmpty();
  }
}
