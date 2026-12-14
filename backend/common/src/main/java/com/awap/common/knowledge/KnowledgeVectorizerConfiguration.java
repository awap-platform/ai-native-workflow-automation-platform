package com.awap.common.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Selects exactly one {@link TextVectorizer} from {@code awap.knowledge.retrieval.provider} (issue
 * 549). The default {@code local-hashed-bow} stays unchanged; {@code http-embedding} is the opt-in
 * learned provider from ADR-0021 Option B. An unknown id creates no bean, so startup fails closed
 * instead of silently selecting the wrong index semantics.
 */
@Configuration
public class KnowledgeVectorizerConfiguration {

  @Bean
  @ConditionalOnProperty(
      name = "awap.knowledge.retrieval.provider",
      havingValue = HashedBagOfWordsVectorizer.ID,
      matchIfMissing = true)
  TextVectorizer localHashedBowVectorizer(
      @Value("${awap.knowledge.vectorizer.dimensions:256}") int dimensions) {
    return new HashedBagOfWordsVectorizer(dimensions);
  }

  @Bean
  @ConditionalOnProperty(
      name = "awap.knowledge.retrieval.provider",
      havingValue = HttpEmbeddingVectorizer.ID)
  TextVectorizer httpEmbeddingVectorizer(
      @Value("${awap.knowledge.vectorizer.dimensions:256}") int dimensions,
      @Value("${awap.knowledge.embedding.endpoint:}") String endpoint,
      @Value("${awap.knowledge.embedding.api-key:}") String apiKey,
      @Value("${awap.knowledge.embedding.model:text-embedding-v1}") String model,
      @Value("${awap.knowledge.embedding.batch-size:16}") int batchSize,
      @Value("${awap.knowledge.embedding.max-attempts:2}") int maxAttempts,
      @Value("${awap.knowledge.embedding.backoff-ms:100}") long backoffMs,
      @Value("${awap.knowledge.embedding.timeout-ms:3000}") long timeoutMs,
      @Value("${awap.knowledge.embedding.tenant-budget-tokens-per-day:100000}") long budget,
      @Value("${awap.knowledge.embedding.allowed-tenants:}") String allowedTenants,
      @Value("${awap.knowledge.embedding.cache-max-entries:256}") int cacheMaxEntries,
      @Value("${awap.knowledge.embedding.circuit-failure-threshold:3}") int failureThreshold,
      @Value("${awap.knowledge.embedding.circuit-open-ms:30000}") long circuitOpenMs,
      @Value("${awap.knowledge.embedding.connect-timeout-ms:2000}") long connectTimeoutMs,
      MeterRegistry meterRegistry,
      ObjectMapper objectMapper,
      KnowledgePiiRedactor piiRedactor) {
    HttpEmbeddingVectorizer.EmbeddingConfig config =
        new HttpEmbeddingVectorizer.EmbeddingConfig(
            endpoint,
            apiKey,
            model,
            dimensions,
            batchSize,
            maxAttempts,
            backoffMs,
            timeoutMs,
            budget,
            parseTenants(allowedTenants),
            cacheMaxEntries,
            failureThreshold,
            circuitOpenMs);
    return new HttpEmbeddingVectorizer(
        config,
        meterRegistry,
        objectMapper,
        piiRedactor,
        new HttpEmbeddingTransport(connectTimeoutMs),
        new HashedBagOfWordsVectorizer(dimensions),
        System::currentTimeMillis);
  }

  static Set<UUID> parseTenants(String allowedTenants) {
    if (allowedTenants == null || allowedTenants.isBlank()) {
      return Set.of();
    }
    try {
      return Arrays.stream(allowedTenants.split(","))
          .map(String::trim)
          .filter(value -> !value.isEmpty())
          .map(UUID::fromString)
          .collect(Collectors.toUnmodifiableSet());
    } catch (IllegalArgumentException ex) {
      throw new IllegalArgumentException(
          "awap.knowledge.embedding.allowed-tenants must be comma-separated tenant UUIDs.", ex);
    }
  }
}
