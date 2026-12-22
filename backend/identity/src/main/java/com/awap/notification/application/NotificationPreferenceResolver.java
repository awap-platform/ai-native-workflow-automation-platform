package com.awap.notification.application;

import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Resolves the channel a notification actually dispatches on for the event category, falling back
 * deterministically EMAIL then WEB when the requested channel is disabled.
 */
@Component
public class NotificationPreferenceResolver {

  private final NotificationPreferenceService service;
  private final MeterRegistry meterRegistry;

  public NotificationPreferenceResolver(
      NotificationPreferenceService service, MeterRegistry meterRegistry) {
    this.service = service;
    this.meterRegistry = meterRegistry;
  }

  public Resolution resolve(
      UUID tenantId, String eventType, NotificationChannel requested, String templateKey) {
    NotificationCategory category =
        NotificationCategory.fromEventType(eventType == null ? templateKey : eventType);
    Set<NotificationChannel> enabled = service.enabledChannels(tenantId, category);
    NotificationChannel applied;
    String reason;
    if (enabled.contains(requested)) {
      applied = requested;
      reason = "requested";
    } else {
      List<NotificationChannel> fallback =
          List.of(NotificationChannel.EMAIL, NotificationChannel.WEB);
      applied =
          fallback.stream()
              .filter(enabled::contains)
              .findFirst()
              .orElse(category.mandatory() ? NotificationChannel.EMAIL : NotificationChannel.WEB);
      reason = category.mandatory() ? "mandatory" : "fallback";
    }
    meterRegistry
        .counter(
            NotificationPreferenceService.APPLIED_METRIC,
            "category",
            category.name(),
            "requested",
            requested.name(),
            "channel",
            applied.name(),
            "reason",
            reason)
        .increment();
    return new Resolution(category, applied, reason);
  }

  public record Resolution(
      NotificationCategory category, NotificationChannel channel, String reason) {}
}
