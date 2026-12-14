package com.awap.common.knowledge;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

/** Learned embedding provider contract, budget, cache, breaker and fallback (issue 549). */
class HttpEmbeddingVectorizerTest {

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

  private static List<String> inputs(ObjectMapper mapper, String body) {
    try {
      JsonNode input = mapper.readTree(body).path("input");
      List<String> values = new ArrayList<>();
      input.forEach(node -> values.add(node.asText()));
      return values;
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  @Test
  void batchesAreDeterministicNormalisedAndSplitByBatchSize() {
    List<String> captured = new ArrayList<>();
    EmbeddingTransport transport =
        (url, apiKey, body, timeout) -> {
          List<String> inputs = inputs(mapper, body);
          captured.addAll(inputs);
          assertThat(apiKey).isEqualTo("test-key");
          float[][] vectors = new float[inputs.size()][];
          for (int index = 0; index < inputs.size(); index += 1) {
            vectors[index] = vector(inputs.get(index).length(), 1);
          }
          return new EmbeddingTransport.Response(200, embeddingResponse(vectors));
        };
    HttpEmbeddingVectorizer provider = provider(transport);

    float[][] vectors = provider.vectorizeBatch(TENANT, List.of("a", "bb", "ccc"));

    assertThat(captured).containsExactly("a", "bb", "ccc");
    assertThat(vectors.length).isEqualTo(3);
    for (float[] vector : vectors) {
      assertThat(vector.length).isEqualTo(DIMENSIONS);
    }
    assertThat(provider.id()).isEqualTo("http-embedding");
    assertThat(provider.version()).isEqualTo("embedding-model-v1");
    assertThat(provider.dimensions()).isEqualTo(DIMENSIONS);
    for (float[] vector : vectors) {
      double norm = 0.0;
      for (float value : vector) {
        norm += value * value;
      }
      assertThat(Math.sqrt(norm)).isCloseTo(1.0, org.assertj.core.data.Offset.offset(0.0001));
    }
    assertThat(vectors[0][0]).isCloseTo(0.7071f, org.assertj.core.data.Offset.offset(0.001f));
    assertThat(
            registry
                .get("awap.knowledge.embedding.requests")
                .tag("outcome", "success")
                .counter()
                .count())
        .isEqualTo(2.0);
  }

  @Test
  void cacheHitAvoidsAProviderCall() {
    AtomicInteger calls = new AtomicInteger();
    EmbeddingTransport transport =
        (url, apiKey, body, timeout) -> {
          calls.incrementAndGet();
          return new EmbeddingTransport.Response(200, embeddingResponse(vector(3, 4)));
        };
    HttpEmbeddingVectorizer provider = provider(transport);

    float[] first = provider.vectorize(TENANT, "hello");
    float[] second = provider.vectorize(TENANT, "hello");
    float[] plain = provider.vectorize("hello");

    assertThat(calls).hasValue(1);
    assertThat(first).isEqualTo(second).isEqualTo(plain);
    assertThat(first[0]).isCloseTo(0.6f, org.assertj.core.data.Offset.offset(0.0001f));
    assertThat(first[1]).isCloseTo(0.8f, org.assertj.core.data.Offset.offset(0.0001f));
    assertThat(
            registry.get("awap.knowledge.embedding.cache").tag("result", "hit").counter().count())
        .isEqualTo(2.0);
    assertThat(
            registry.get("awap.knowledge.embedding.cache").tag("result", "miss").counter().count())
        .isEqualTo(1.0);
  }

  @Test
  void redactsPiiBeforeSendingTheCapturedPayload() {
    AtomicReference<String> captured = new AtomicReference<>();
    HttpEmbeddingVectorizer provider =
        provider(
            (url, apiKey, payload, timeout) -> {
              captured.set(payload);
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(1)));
            });

    assertThat(provider.vectorize(TENANT, "Email jane@example.com about leave"))
        .hasSize(DIMENSIONS);
    assertThat(captured.get()).doesNotContain("jane@example.com").contains("[email]");
  }

  @Test
  void tenantMustOptInBeforeAnyProviderCall() {
    AtomicInteger calls = new AtomicInteger();
    HttpEmbeddingVectorizer provider =
        provider(
            config(100_000, Set.of(OTHER_TENANT), 1, 0, 1_000, 3),
            (url, apiKey, body, timeout) -> {
              calls.incrementAndGet();
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(1)));
            },
            clock::get);

    float[] vector = provider.vectorize(TENANT, "policy text");

    assertThat(calls).hasValue(0);
    assertThat(vector)
        .isEqualTo(new HashedBagOfWordsVectorizer(DIMENSIONS).vectorize("policy text"));
    assertThat(
            registry
                .get("awap.knowledge.embedding.fallback")
                .tag("reason", "not-enabled")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void budgetExhaustionFallsBackToLexicalForThatTenant() {
    AtomicInteger calls = new AtomicInteger();
    HttpEmbeddingVectorizer provider =
        provider(
            config(2, Set.of(TENANT), 1, 0, 1_000, 3),
            (url, apiKey, body, timeout) -> {
              calls.incrementAndGet();
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(1)));
            },
            clock::get);

    provider.vectorize(TENANT, "abcd");
    provider.vectorize(TENANT, "efgh");
    float[] fallback = provider.vectorize(TENANT, "ijkl");

    assertThat(calls).hasValue(2);
    assertThat(fallback).isEqualTo(new HashedBagOfWordsVectorizer(DIMENSIONS).vectorize("ijkl"));
    assertThat(
            registry
                .get("awap.knowledge.embedding.fallback")
                .tag("reason", "budget")
                .counter()
                .count())
        .isEqualTo(1.0);
  }

  @Test
  void circuitBreakerOpensAndRecoversAfterTheWindow() {
    AtomicBoolean healthy = new AtomicBoolean(false);
    AtomicInteger calls = new AtomicInteger();
    HttpEmbeddingVectorizer provider =
        provider(
            config(100_000, Set.of(TENANT), 1, 0, 50, 1),
            (url, apiKey, body, timeout) -> {
              calls.incrementAndGet();
              if (!healthy.get()) {
                return new EmbeddingTransport.Response(500, "down");
              }
              return new EmbeddingTransport.Response(200, embeddingResponse(vector(1)));
            },
            clock::get);

    provider.vectorize(TENANT, "first");
    provider.vectorize(TENANT, "second");
    assertThat(calls).hasValue(1);
    assertThat(
            registry
                .get("awap.knowledge.embedding.fallback")
                .tag("reason", "circuit-open")
                .counter()
                .count())
        .isEqualTo(1.0);

    healthy.set(true);
    clock.set(51);
    float[] recovered = provider.vectorize(TENANT, "third");

    assertThat(calls).hasValue(2);
    assertThat(recovered).isEqualTo(vector(1));
  }
}
