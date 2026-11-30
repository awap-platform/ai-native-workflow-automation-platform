package com.awap.engine.application;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Micrometer instrumentation for idempotent workflow-start races (issue #411).
 *
 * <ul>
 *   <li>{@code awap.idempotency.races} — the outcome of a start that collided on the {@code
 *       (tenant_id, idempotency_key)} unique constraint, tagged with {@code outcome} ({@code
 *       replayed}, {@code conflict} or {@code error}).
 * </ul>
 */
@Component
public class IdempotencyRaceMetrics {

  public static final String RACES = "awap.idempotency.races";

  public static final String OUTCOME_REPLAYED = "replayed";
  public static final String OUTCOME_CONFLICT = "conflict";
  public static final String OUTCOME_ERROR = "error";

  private static final Logger LOGGER = LoggerFactory.getLogger(IdempotencyRaceMetrics.class);

  private final MeterRegistry meterRegistry;

  public IdempotencyRaceMetrics(MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  /** The losing start collided and the stored payload matched, so the winner was replayed. */
  public void recordReplayed() {
    meterRegistry.counter(RACES, "outcome", OUTCOME_REPLAYED).increment();
  }

  /** The losing start collided with a different payload and was rejected with a {@code 409}. */
  public void recordConflict() {
    meterRegistry.counter(RACES, "outcome", OUTCOME_CONFLICT).increment();
  }

  /** The collision was not an idempotency reuse (blank key or a different unique constraint). */
  public void recordError() {
    meterRegistry.counter(RACES, "outcome", OUTCOME_ERROR).increment();
    LOGGER.warn("A workflow start collided on a non-idempotency constraint.");
  }
}
