package com.awap.notification.application;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Expands a user recipient reference into the active device tokens of that tenant user. */
@Component
public class PushRecipientResolver {

  public static final String SKIPPED_METRIC = "awap.push.notifications.skipped";
  public static final String SENT_METRIC = "awap.push.notifications.sent";

  private final DeviceTokenService deviceTokenService;
  private final MeterRegistry meterRegistry;

  public PushRecipientResolver(DeviceTokenService deviceTokenService, MeterRegistry meterRegistry) {
    this.deviceTokenService = deviceTokenService;
    this.meterRegistry = meterRegistry;
  }

  /**
   * Returns the active device tokens for a user id recipient, or the literal token if not a UUID.
   */
  public List<String> resolve(UUID tenantId, String recipient) {
    if (recipient == null || recipient.isBlank()) {
      meterRegistry.counter(SKIPPED_METRIC, "reason", "no_active_token").increment();
      return List.of();
    }
    UUID userId;
    try {
      userId = UUID.fromString(recipient.trim());
    } catch (IllegalArgumentException ex) {
      return List.of(recipient.trim());
    }
    List<String> tokens = deviceTokenService.activeTokens(tenantId, userId);
    if (tokens.isEmpty()) {
      meterRegistry.counter(SKIPPED_METRIC, "reason", "no_active_token").increment();
    }
    return tokens;
  }

  public void recordSent() {
    meterRegistry.counter(SENT_METRIC).increment();
  }
}
