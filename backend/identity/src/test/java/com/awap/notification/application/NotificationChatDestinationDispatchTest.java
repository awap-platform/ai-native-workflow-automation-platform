package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NotificationChatDestinationDispatchTest {

  @Test
  void resolvesTheChatDestinationRecipientBeforeDispatch() {
    UUID tenant = UUID.randomUUID();
    Instant now = Instant.parse("2026-06-01T09:00:00Z");
    Map<String, NotificationDelivery> rows = new HashMap<>();
    NotificationDeliveryRepository repository = mock(NotificationDeliveryRepository.class);
    NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
    ChatDestinationResolver resolver = mock(ChatDestinationResolver.class);
    AtomicReference<String> recipient = new AtomicReference<>();
    NotificationChannelAdapter slack =
        new NotificationChannelAdapter() {
          @Override
          public NotificationChannel channel() {
            return NotificationChannel.SLACK;
          }

          @Override
          public String dispatch(NotificationMessage message) {
            recipient.set(message.recipient());
            return "ts-1";
          }
        };
    NotificationService service =
        new NotificationService(
            List.of(slack),
            renderer,
            mock(OutboxEventPublisher.class),
            repository,
            NotificationRetryPolicy.defaults(),
            262_144,
            0L,
            Clock.fixed(now, ZoneOffset.UTC),
            new SimpleMeterRegistry(),
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            null,
            null,
            null,
            resolver);
    when(resolver.resolve(tenant, NotificationChannel.SLACK))
        .thenReturn(Optional.of("https://hooks.slack.com/services/T000/B000/secret"));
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

    service.send(
        tenant,
        "ignored",
        NotificationChannel.SLACK,
        "task-assigned",
        "en",
        "{}",
        "k",
        null,
        "TASK_ASSIGNED");

    assertThat(recipient.get()).isEqualTo("https://hooks.slack.com/services/T000/B000/secret");
  }
}
