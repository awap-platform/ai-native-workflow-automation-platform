package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.identity.infrastructure.security.KafkaTenantContext;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * End-to-end PUSH delivery through the listener, resolver, NotificationService and retry state
 * (issue 632).
 */
class PushNotificationIT {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID USER = UUID.randomUUID();
  private static final String TOKEN_A = "fcm-token-aaaaaaaaaaaaaaaa111111";
  private static final String TOKEN_B = "apns-token-bbbbbbbbbbbbbbbb222222";
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");

  private final Map<String, NotificationDelivery> rows = new HashMap<>();
  private final NotificationDeliveryRepository repository =
      mock(NotificationDeliveryRepository.class);
  private final NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final DeviceTokenService deviceTokens = mock(DeviceTokenService.class);
  private final KafkaTenantContext tenantContext = mock(KafkaTenantContext.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private Function<String, String> provider = token -> "msg-" + token;
  private final NotificationChannelAdapter adapter =
      new NotificationChannelAdapter() {
        @Override
        public NotificationChannel channel() {
          return NotificationChannel.PUSH;
        }

        @Override
        public String dispatch(NotificationMessage message) {
          return provider.apply(message.recipient());
        }
      };
  private NotificationRequestedEventListener listener;
  private NotificationService service;

  @BeforeEach
  void setUp() {
    service =
        new NotificationService(
            List.of(adapter),
            renderer,
            outbox,
            repository,
            NotificationRetryPolicy.defaults(),
            262_144,
            60_000L,
            Clock.fixed(NOW, ZoneOffset.UTC),
            registry,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            null,
            deviceTokens,
            null,
            null);
    PushRecipientResolver resolver = new PushRecipientResolver(deviceTokens, registry);
    listener =
        new NotificationRequestedEventListener(
            new ObjectMapper(), service, tenantContext, resolver);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              ((Runnable) invocation.getArgument(1)).run();
              return null;
            })
        .when(tenantContext)
        .run(any(), any());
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

  private String event(String key) {
    return "{\"tenantId\":\""
        + TENANT
        + "\",\"recipient\":\""
        + USER
        + "\",\"channel\":\"PUSH\",\"templateKey\":\"task-assigned\",\"locale\":\"en\","
        + "\"variablesJson\":\"{}\",\"dedupeKey\":\""
        + key
        + "\",\"eventType\":\"TASK_ASSIGNED\"}";
  }

  @Test
  void fansAPushNotificationOutToAllActiveTokensAndRecordsProviderMessageIds() {
    when(deviceTokens.activeTokens(TENANT, USER)).thenReturn(List.of(TOKEN_A, TOKEN_B));

    listener.onMessage(event("fanout"));

    assertThat(rows).hasSize(2);
    assertThat(rows.values())
        .allSatisfy(
            row -> {
              assertThat(row.getStatus()).isEqualTo(NotificationDelivery.SENT);
              assertThat(row.getProviderMessageId()).isEqualTo("msg-" + row.getRecipient());
            });
    assertThat(rows.values())
        .extracting(NotificationDelivery::getRecipient)
        .containsExactlyInAnyOrder(TOKEN_A, TOKEN_B);
    assertThat(registry.get(PushRecipientResolver.SENT_METRIC).counter().count()).isEqualTo(2);
  }

  @Test
  void revokesATokenOnPermanentProviderRejectionAndStopsSendingToIt() {
    when(deviceTokens.activeTokens(TENANT, USER)).thenReturn(List.of(TOKEN_B));
    provider =
        token -> {
          throw NotificationDeliveryException.permanent("FCM_REJECTED", "invalid registration");
        };

    listener.onMessage(event("rejected"));

    verify(deviceTokens).revokeIfPush(TENANT, NotificationChannel.PUSH, TOKEN_B, "FCM_REJECTED");
    assertThat(rows.values())
        .singleElement()
        .satisfies(row -> assertThat(row.getStatus()).isEqualTo(NotificationDelivery.FAILED));

    rows.clear();
    when(deviceTokens.activeTokens(TENANT, USER)).thenReturn(List.of());
    listener.onMessage(event("rejected-2"));
    assertThat(rows).isEmpty();
    assertThat(
            registry
                .get(PushRecipientResolver.SKIPPED_METRIC)
                .tag("reason", "no_active_token")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void leavesTheTokenActiveOnARetryableFailureForTheRetryScheduler() {
    when(deviceTokens.activeTokens(TENANT, USER)).thenReturn(List.of(TOKEN_A));
    provider =
        token -> {
          throw NotificationDeliveryException.retryable("FCM_UNAVAILABLE", "provider 503");
        };

    listener.onMessage(event("retry"));

    verify(deviceTokens, never()).revokeIfPush(any(), any(), any(), anyString());
    assertThat(rows.values())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getStatus()).isEqualTo(NotificationDelivery.RETRYING);
              assertThat(row.getNextAttemptAt()).isAfter(NOW);
            });
  }

  @Test
  void refusesAPushWithNoActiveTokenAndRecordsTheSkippedMetric() {
    when(deviceTokens.activeTokens(TENANT, USER)).thenReturn(List.of());

    listener.onMessage(event("none"));

    assertThat(rows).isEmpty();
    verify(outbox, never()).publish(any(), any(), any(), any(), any());
    assertThat(
            registry
                .get(PushRecipientResolver.SKIPPED_METRIC)
                .tag("reason", "no_active_token")
                .counter()
                .count())
        .isEqualTo(1);
  }
}
