package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NotificationDispatchPreferenceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");

  private final NotificationPreferenceService preferences =
      mock(NotificationPreferenceService.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final Map<String, NotificationDelivery> rows = new HashMap<>();
  private final NotificationDeliveryRepository repository =
      mock(NotificationDeliveryRepository.class);
  private final NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final NotificationPreferenceResolver resolver =
      new NotificationPreferenceResolver(preferences, registry);
  private final AtomicReference<NotificationChannel> dispatched = new AtomicReference<>();
  private NotificationService service;

  @BeforeEach
  void setUp() {
    NotificationChannelAdapter email = adapter(NotificationChannel.EMAIL);
    NotificationChannelAdapter web = adapter(NotificationChannel.WEB);
    NotificationChannelAdapter sms = adapter(NotificationChannel.SMS);
    service =
        new NotificationService(
            List.of(email, web, sms),
            renderer,
            outbox,
            repository,
            NotificationRetryPolicy.defaults(),
            262_144,
            0L,
            Clock.fixed(NOW, ZoneOffset.UTC),
            registry,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            null,
            null,
            resolver,
            null);
    when(repository.save(any(NotificationDelivery.class)))
        .thenAnswer(
            invocation -> {
              NotificationDelivery row = invocation.getArgument(0);
              rows.put(row.getDedupeKey(), row);
              return row;
            });
    when(repository.findByTenantIdAndDedupeKey(any(), anyString()))
        .thenAnswer(invocation -> Optional.ofNullable(rows.get(invocation.getArgument(1))));
    when(renderer.render(any(UUID.class), anyString(), anyString(), anyString()))
        .thenReturn(new NotificationTemplateRenderer.RenderedNotificationTemplate("Title", "Body"));
  }

  private NotificationChannelAdapter adapter(NotificationChannel channel) {
    return new NotificationChannelAdapter() {
      @Override
      public NotificationChannel channel() {
        return channel;
      }

      @Override
      public String dispatch(NotificationMessage message) {
        dispatched.set(message.channel());
        return "provider-id";
      }
    };
  }

  @Test
  void dispatchesOnAnEnabledChannelAndRecordsThePreferenceApplied() {
    when(preferences.enabledChannels(TENANT, NotificationCategory.TASK))
        .thenReturn(EnumSet.of(NotificationChannel.EMAIL, NotificationChannel.SMS));

    service.send(
        TENANT,
        "+90" + "5551234567",
        NotificationChannel.SMS,
        "task-assigned",
        "en",
        "{}",
        null,
        null,
        "TASK_ASSIGNED");

    assertThat(dispatched.get()).isEqualTo(NotificationChannel.SMS);
    assertThat(
            registry
                .get(NotificationPreferenceService.APPLIED_METRIC)
                .tag("category", "TASK")
                .tag("requested", "SMS")
                .tag("channel", "SMS")
                .tag("reason", "requested")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void fallsBackToTheDocumentedDefaultChannelWhenThePreferredOneIsDisabled() {
    when(preferences.enabledChannels(TENANT, NotificationCategory.TASK))
        .thenReturn(EnumSet.of(NotificationChannel.WEB));

    service.send(
        TENANT,
        "user-1",
        NotificationChannel.SMS,
        "task-assigned",
        "en",
        "{}",
        null,
        null,
        "TASK_ASSIGNED");

    assertThat(dispatched.get()).isEqualTo(NotificationChannel.WEB);
    assertThat(
            registry
                .get(NotificationPreferenceService.APPLIED_METRIC)
                .tag("reason", "fallback")
                .tag("channel", "WEB")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void neverDropsASecurityNotificationEvenWithAllChannelsDisabled() {
    when(preferences.enabledChannels(TENANT, NotificationCategory.SECURITY))
        .thenReturn(EnumSet.noneOf(NotificationChannel.class));

    service.send(
        TENANT,
        "a@example.com",
        NotificationChannel.SMS,
        "task-assigned",
        "en",
        "{}",
        null,
        null,
        "SECURITY_ALERT");

    assertThat(dispatched.get()).isEqualTo(NotificationChannel.EMAIL);
    assertThat(
            registry
                .get(NotificationPreferenceService.APPLIED_METRIC)
                .tag("category", "SECURITY")
                .tag("reason", "mandatory")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void resolvesCategoriesFromEventTypesAndTemplateFallbacks() {
    assertThat(NotificationCategory.fromEventType("SLA_BREACH"))
        .isEqualTo(NotificationCategory.SLA);
    assertThat(NotificationCategory.fromEventType("TASK_ASSIGNED"))
        .isEqualTo(NotificationCategory.TASK);
    assertThat(NotificationCategory.fromEventType("WORKFLOW_FAILED"))
        .isEqualTo(NotificationCategory.WORKFLOW);
    assertThat(NotificationCategory.fromEventType("TENANT_SIGNUP"))
        .isEqualTo(NotificationCategory.SECURITY);
    assertThat(NotificationCategory.fromEventType("DAILY_DIGEST"))
        .isEqualTo(NotificationCategory.SYSTEM);
    assertThat(NotificationCategory.fromEventType(null)).isEqualTo(NotificationCategory.SYSTEM);
    when(preferences.enabledChannels(eq(TENANT), eq(NotificationCategory.SYSTEM)))
        .thenReturn(EnumSet.of(NotificationChannel.EMAIL));
    assertThat(resolver.resolve(TENANT, null, NotificationChannel.SMS, "generic").channel())
        .isEqualTo(NotificationChannel.EMAIL);
  }
}
