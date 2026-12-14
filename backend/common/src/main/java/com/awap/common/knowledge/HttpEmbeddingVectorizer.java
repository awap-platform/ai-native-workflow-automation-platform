package com.awap.common.knowledge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Optional learned embedding provider behind {@link TextVectorizer} (ADR-0021 Option B, issue 549).
 *
 * <p>The provider calls an OpenAI-compatible {@code /embeddings} endpoint, batches indexing
 * requests, retries transient failures, caches by text hash + provider id + version, enforces a
 * per-tenant daily token budget and opens a circuit breaker after repeated failures. When a tenant
 * is not opted in, the budget is exhausted, the breaker is open or the provider fails, the vector
 * is produced by the injected lexical fallback so search stays available while the fallback metric
 * makes the degradation visible. Text is PII-redacted before it leaves the trust boundary, and the
 * payload is never logged.
 */
public class HttpEmbeddingVectorizer implements TextVectorizer {

  public static final String PROVIDER_ID = "http-embedding";
  private static final long ESTIMATED_CHARS_PER_TOKEN = 4L;

  /** Configuration for one provider instance; validated in the constructor. */
  public record EmbeddingConfig(
      String endpoint,
      String apiKey,
      String model,
      int dimensions,
      int batchSize,
      int maxAttempts,
      long backoffMs,
      long timeoutMs,
      long tenantDailyTokenBudget,
      Set<UUID> allowedTenants,
      int cacheMaxEntries,
      int failureThreshold,
      long circuitOpenMs) {}

  private final EmbeddingConfig config;
  private final MeterRegistry meterRegistry;
  private final ObjectMapper objectMapper;
  private final KnowledgePiiRedactor piiRedactor;
  private final EmbeddingTransport transport;
  private final TextVectorizer fallback;
  private final LongSupplier nowMillis;
  private final Map<UUID, AtomicLong> spentTokens = new ConcurrentHashMap<>();
  private final AtomicInteger consecutiveFailures = new AtomicInteger();
  private volatile long openUntilMillis;
  private final Map<String, float[]> cache =
      new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) {
          return size() > config.cacheMaxEntries();
        }
      };

  public HttpEmbeddingVectorizer(
      EmbeddingConfig config,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      KnowledgePiiRedactor piiRedactor,
      EmbeddingTransport transport,
      TextVectorizer fallback,
      LongSupplier nowMillis) {
    if (config.dimensions() < 16 || config.dimensions() > 4_096) {
      throw new IllegalArgumentException("Embedding dimensions must be between 16 and 4096.");
    }
    if (config.batchSize() < 1 || config.maxAttempts() < 1 || config.cacheMaxEntries() < 1) {
      throw new IllegalArgumentException("Embedding batch, attempts and cache must be positive.");
    }
    if (fallback.dimensions() != config.dimensions()) {
      throw new IllegalArgumentException(
          "Fallback vectorizer dimensions must equal the embedding provider dimensions.");
    }
    this.config = config;
    this.meterRegistry = meterRegistry;
    this.objectMapper = objectMapper;
    this.piiRedactor = piiRedactor;
    this.transport = transport;
    this.fallback = fallback;
    this.nowMillis = nowMillis;
  }

  @Override
  public String id() {
    return PROVIDER_ID;
  }

  @Override
  public String version() {
    return config.model();
  }

  @Override
  public int dimensions() {
    return config.dimensions();
  }

  @Override
  public float[] vectorize(String text) {
    return vectorize((UUID) null, text);
  }

  @Override
  public float[] vectorize(UUID tenantId, String text) {
    if (text == null || text.isBlank()) {
      throw new IllegalArgumentException("Vectorizer text must not be blank.");
    }
    return vectorizeBatch(tenantId, List.of(text))[0];
  }

  @Override
  public float[][] vectorizeBatch(UUID tenantId, List<String> texts) {
    if (texts == null) {
      throw new IllegalArgumentException("Embedding batch must not be null.");
    }
    float[][] results = new float[texts.size()][];
    if (texts.isEmpty()) {
      return results;
    }
    List<String> safeTexts = new ArrayList<>(texts.size());
    for (String text : texts) {
      if (text == null || text.isBlank()) {
        throw new IllegalArgumentException("Vectorizer text must not be blank.");
      }
      safeTexts.add(piiRedactor.redact(text));
    }

    List<Integer> missing = new ArrayList<>();
    for (int index = 0; index < safeTexts.size(); index += 1) {
      float[] cached = cacheGet(cacheKey(safeTexts.get(index)));
      if (cached != null) {
        results[index] = cached.clone();
        meterRegistry.counter("awap.knowledge.embedding.cache", "result", "hit").increment();
      } else {
        missing.add(index);
        meterRegistry.counter("awap.knowledge.embedding.cache", "result", "miss").increment();
      }
    }
    if (missing.isEmpty()) {
      return results;
    }

    String fallbackReason = unavailableReason(tenantId, safeTexts, missing);
    if (fallbackReason != null) {
      for (int index : missing) {
        results[index] = lexicalFallback(safeTexts.get(index));
      }
      meterRegistry
          .counter("awap.knowledge.embedding.fallback", "reason", fallbackReason)
          .increment();
      return results;
    }

    for (int start = 0; start < missing.size(); start += config.batchSize()) {
      List<Integer> batch =
          missing.subList(start, Math.min(missing.size(), start + config.batchSize()));
      embedBatch(tenantId, safeTexts, batch, results);
    }
    return results;
  }

  private String unavailableReason(UUID tenantId, List<String> texts, List<Integer> missing) {
    if (tenantId != null && !config.allowedTenants().contains(tenantId)) {
      return "not-enabled";
    }
    if (nowMillis.getAsLong() < openUntilMillis) {
      return "circuit-open";
    }
    if (tenantId != null) {
      long tokens = 0;
      for (int index : missing) {
        tokens += estimateTokens(texts.get(index));
      }
      if (!tryConsumeBudget(tenantId, tokens)) {
        return "budget";
      }
    }
    return null;
  }

  private void embedBatch(
      UUID tenantId, List<String> texts, List<Integer> batch, float[][] results) {
    List<String> inputs = batch.stream().map(texts::get).toList();
    for (int attempt = 1; attempt <= config.maxAttempts(); attempt += 1) {
      try {
        String body = requestBody(inputs);
        EmbeddingTransport.Response response =
            transport.post(
                config.endpoint(), config.apiKey(), body, Duration.ofMillis(config.timeoutMs()));
        if (response.status() / 100 != 2) {
          throw new IOException("Embedding provider returned status " + response.status());
        }
        float[][] vectors = parseResponse(response.body(), inputs.size());
        for (int offset = 0; offset < batch.size(); offset += 1) {
          float[] vector = vectors[offset];
          cachePut(cacheKey(inputs.get(offset)), vector);
          results[batch.get(offset)] = vector.clone();
        }
        consecutiveFailures.set(0);
        openUntilMillis = 0L;
        meterRegistry
            .counter("awap.knowledge.embedding.requests", "outcome", "success")
            .increment();
        return;
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("Embedding request was interrupted.", ex);
      } catch (Exception ex) {
        meterRegistry
            .counter("awap.knowledge.embedding.requests", "outcome", "failure")
            .increment();
        if (attempt < config.maxAttempts() && backoff(attempt)) {
          continue;
        }
        openCircuitIfNeeded();
        for (int index : batch) {
          results[index] = lexicalFallback(texts.get(index));
        }
        meterRegistry
            .counter("awap.knowledge.embedding.fallback", "reason", "provider-error")
            .increment();
        break;
      }
    }
  }

  private boolean backoff(int attempt) {
    if (config.backoffMs() <= 0) {
      return true;
    }
    try {
      Thread.sleep(config.backoffMs() * attempt);
      return true;
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  private void openCircuitIfNeeded() {
    int failures = consecutiveFailures.incrementAndGet();
    if (failures >= config.failureThreshold()) {
      openUntilMillis = nowMillis.getAsLong() + config.circuitOpenMs();
    }
  }

  private String requestBody(List<String> inputs) throws IOException {
    ObjectNode root = objectMapper.createObjectNode();
    root.put("model", config.model());
    ArrayNode input = root.putArray("input");
    inputs.forEach(input::add);
    return objectMapper.writeValueAsString(root);
  }

  private float[][] parseResponse(String body, int expected) throws IOException {
    JsonNode data = objectMapper.readTree(body).path("data");
    if (!data.isArray() || data.size() != expected) {
      throw new IOException("Embedding response must contain one entry per input.");
    }
    float[][] vectors = new float[expected][];
    for (JsonNode entry : data) {
      int index = entry.path("index").asInt(-1);
      JsonNode embedding = entry.path("embedding");
      if (index < 0 || index >= expected || vectors[index] != null) {
        throw new IOException("Embedding response has a missing or duplicate index.");
      }
      if (!embedding.isArray() || embedding.size() != config.dimensions()) {
        throw new IOException("Embedding response has a dimension mismatch.");
      }
      float[] vector = new float[config.dimensions()];
      for (int position = 0; position < vector.length; position += 1) {
        JsonNode value = embedding.get(position);
        if (!value.isNumber()) {
          throw new IOException("Embedding response contains a non-numeric value.");
        }
        float parsed = (float) value.asDouble();
        if (!Float.isFinite(parsed)) {
          throw new IOException("Embedding response contains a non-finite value.");
        }
        vector[position] = parsed;
      }
      vectors[index] = normalize(vector);
    }
    return vectors;
  }

  private static float[] normalize(float[] vector) throws IOException {
    double norm = 0.0;
    for (float value : vector) {
      norm += value * value;
    }
    if (norm <= 0.0 || !Double.isFinite(norm)) {
      throw new IOException("Embedding response cannot be normalized.");
    }
    float scale = (float) (1.0 / Math.sqrt(norm));
    for (int index = 0; index < vector.length; index += 1) {
      vector[index] *= scale;
    }
    return vector;
  }

  private float[] lexicalFallback(String text) {
    return fallback.vectorize(text);
  }

  private boolean tryConsumeBudget(UUID tenantId, long tokens) {
    AtomicLong spent = spentTokens.computeIfAbsent(tenantId, ignored -> new AtomicLong());
    synchronized (spent) {
      if (spent.get() + tokens > config.tenantDailyTokenBudget()) {
        return false;
      }
      spent.addAndGet(tokens);
      return true;
    }
  }

  private static long estimateTokens(String text) {
    return Math.max(
        1L, (text.length() + ESTIMATED_CHARS_PER_TOKEN - 1) / ESTIMATED_CHARS_PER_TOKEN);
  }

  private synchronized float[] cacheGet(String key) {
    return cache.get(key);
  }

  private synchronized void cachePut(String key, float[] vector) {
    cache.put(key, vector.clone());
  }

  private String cacheKey(String text) {
    return id() + ":" + version() + ":" + text.hashCode() + ":" + text.length();
  }
}
