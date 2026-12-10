package com.awap.notification.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.notification.domain.DedupePolicy;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * Transactional enqueue path for notifications whose sender owns the commit (issue 522).
 *
 * <p>{@link NotificationService#send} performs the provider call on the caller's thread, which is
 * right for a Kafka consumer but wrong for a business transaction: a rolled-back signup would still
 * mail the user. This class only writes the durable delivery row, due immediately, so the row
 * commits or disappears with the business transaction; {@link NotificationRetryScheduler} performs
 * the provider call afterwards.
 */
@Service
public class NotificationEnqueuer {

  static final String ENQUEUED_METRIC = "awap.notification.enqueued";
  static final String DUPLICATE_REASON = "existing";
  static final String CONSTRAINT_REASON = "constraint";

  private static final Logger log = LoggerFactory.getLogger(NotificationEnqueuer.class);

  private final Map<NotificationChannel, NotificationChannelAdapter> adapters =
      new EnumMap<>(NotificationChannel.class);
  private final NotificationDeliveryRepository deliveryRepository;
  private final NotificationDedupeKeyFactory dedupeKeyFactory;
  private final NotificationDedupeWindowResolver dedupeWindowResolver;
  private final MeterRegistry meterRegistry;
  private final Clock clock;

  @Autowired
  public NotificationEnqueuer(
      List<NotificationChannelAdapter> channelAdapters,
      NotificationDeliveryRepository deliveryRepository,
      NotificationDedupeKeyFactory dedupeKeyFactory,
      NotificationDedupeWindowResolver dedupeWindowResolver,
      MeterRegistry meterRegistry) {
    this(
        channelAdapters,
        deliveryRepository,
        dedupeKeyFactory,
        dedupeWindowResolver,
        meterRegistry,
        Clock.systemUTC());
  }

  NotificationEnqueuer(
      List<NotificationChannelAdapter> channelAdapters,
      NotificationDeliveryRepository deliveryRepository,
      NotificationDedupeKeyFactory dedupeKeyFactory,
      NotificationDedupeWindowResolver dedupeWindowResolver,
      MeterRegistry meterRegistry,
      Clock clock) {
    for (NotificationChannelAdapter adapter : channelAdapters) {
      adapters.put(adapter.channel(), adapter);
    }
    this.deliveryRepository = deliveryRepository;
    this.dedupeKeyFactory = dedupeKeyFactory;
    this.dedupeWindowResolver = dedupeWindowResolver;
    this.meterRegistry = meterRegistry;
    this.clock = clock;
  }

  /**
   * Writes one delivery row inside the caller's transaction.
   *
   * @return {@code false} when an active de-duplication window already holds the delivery, or a
   *     concurrent insert won the unique constraint
   */
  public boolean enqueue(
      UUID tenantId,
      String recipient,
      NotificationChannel channel,
      String templateKey,
      String locale,
      String variablesJson,
      String dedupeKey,
      String businessKey,
      String eventType) {
    if (!adapters.containsKey(channel)) {
      throw new AwapException(
          ErrorCode.GENERIC_INTERNAL_ERROR,
          HttpStatus.BAD_REQUEST,
          "No adapter configured for channel " + channel + ".");
    }
    DedupePolicy policy =
        DedupePolicy.forEventType(
            eventType == null ? NotificationService.DEFAULT_EVENT_TYPE : eventType);
    String effectiveKey =
        dedupeKeyFactory.build(
            tenantId,
            channel,
            recipient,
            templateKey,
            policy,
            businessKey,
            variablesJson,
            dedupeKey);
    Instant now = clock.instant();
    Optional<NotificationDelivery> existing =
        deliveryRepository.findByTenantIdAndDedupeKey(tenantId, effectiveKey);
    if (existing.isPresent()) {
      NotificationDelivery row = existing.get();
      if (row.isDedupeActiveAt(now) || !row.isTerminal()) {
        recordSuppressed(policy, templateKey, DUPLICATE_REASON);
        return false;
      }
    }
    NotificationDelivery delivery =
        new NotificationDelivery(
            tenantId,
            effectiveKey,
            channel,
            recipient,
            templateKey,
            locale,
            variablesJson,
            businessKey,
            now.plusSeconds(dedupeWindowResolver.windowSeconds(templateKey)));
    // Due now: the scheduler picks the row up on its next tick, i.e. after this transaction ends.
    delivery.scheduleFirstAttempt(now);
    try {
      deliveryRepository.save(delivery);
    } catch (DataIntegrityViolationException ex) {
      recordSuppressed(policy, templateKey, CONSTRAINT_REASON);
      log.info("Concurrent duplicate notification {} suppressed.", effectiveKey);
      return false;
    }
    meterRegistry.counter(ENQUEUED_METRIC, "template", templateKey).increment();
    return true;
  }

  private void recordSuppressed(DedupePolicy policy, String templateKey, String reason) {
    Counter.builder(NotificationService.SUPPRESSED_METRIC)
        .description("Notifications suppressed by the active de-duplication window.")
        .tag("policy", policy.name())
        .tag("template", templateKey == null ? "unknown" : templateKey)
        .tag("reason", reason)
        .register(meterRegistry)
        .increment();
  }
}
