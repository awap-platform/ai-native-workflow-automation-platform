package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.ChatDestinationRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ChatDestinationResolverTest {

  private final ChatDestinationRepository repository = mock(ChatDestinationRepository.class);
  private final ChatDestinationResolver resolver = new ChatDestinationResolver(repository);

  @Test
  void resolvesOnlyChatChannelsFromTheActiveDestination() {
    UUID tenant = UUID.randomUUID();
    when(repository.findActiveWebhook(tenant, NotificationChannel.SLACK))
        .thenReturn(Optional.of("https://hooks.slack.com/services/x"));
    assertThat(resolver.resolve(tenant, NotificationChannel.EMAIL)).isEmpty();
    assertThat(resolver.resolve(tenant, NotificationChannel.SLACK))
        .contains("https://hooks.slack.com/services/x");
    assertThat(resolver.resolve(tenant, NotificationChannel.TEAMS)).isEmpty();
  }
}
