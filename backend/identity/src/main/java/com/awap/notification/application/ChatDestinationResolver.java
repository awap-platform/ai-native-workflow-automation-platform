package com.awap.notification.application;

import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.ChatDestinationRepository;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** Resolves an enabled, non-deleted chat destination at send time for SLACK/TEAMS. */
@Component
public class ChatDestinationResolver {

  private final ChatDestinationRepository repository;

  public ChatDestinationResolver(ChatDestinationRepository repository) {
    this.repository = repository;
  }

  public Optional<String> resolve(UUID tenantId, NotificationChannel channel) {
    if (channel != NotificationChannel.SLACK && channel != NotificationChannel.TEAMS) {
      return Optional.empty();
    }
    return repository.findActiveWebhook(tenantId, channel);
  }
}
