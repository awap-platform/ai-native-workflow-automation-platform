package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.awap.engine.application.OutboxEventPublisher;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationDedupeKeyFactory;
import com.awap.notification.domain.NotificationDelivery;
import com.awap.notification.domain.NotificationRetryPolicy;
import com.awap.notification.infrastructure.ChatDestinationRepository;
import com.awap.notification.infrastructure.NotificationDeliveryRepository;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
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
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Dispatches SLACK deliveries to tenant chat destinations through the real store (634). */
@Testcontainers(disabledWithoutDocker = true)
class NotificationChatDestinationIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String URL = "https://hooks.slack.com/services/T000/B000/secret";
  private static JdbcTemplate admin;

  private final Map<String, NotificationDelivery> rows = new HashMap<>();
  private final NotificationDeliveryRepository deliveryRepository =
      mock(NotificationDeliveryRepository.class);
  private final NotificationTemplateRenderer renderer = mock(NotificationTemplateRenderer.class);
  private final OutboxEventPublisher outbox = mock(OutboxEventPublisher.class);
  private final ChatDestinationRepository destinations;
  private final ChatDestinationService destinationService;
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final AtomicReference<String> deliveredTo = new AtomicReference<>();
  private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
  private NotificationService service;
  private UUID tenant;

  NotificationChatDestinationIT() {
    destinations =
        new ChatDestinationRepository(admin, new DeviceTokenProtector("chat-dispatch-it-key"));
    destinationService =
        new ChatDestinationService(
            destinations,
            mock(OrganizationAuditEventRepository.class),
            mock(WebhookProbe.class),
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @BeforeAll
  static void migrate() {
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:db/migration")
        .load()
        .migrate();
    admin =
        new JdbcTemplate(
            new DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
  }

  @BeforeEach
  void setUp() {
    tenant = UUID.randomUUID();
    rows.clear();
    failure.set(null);
    deliveredTo.set(null);
    NotificationChannelAdapter slack =
        new NotificationChannelAdapter() {
          @Override
          public NotificationChannel channel() {
            return NotificationChannel.SLACK;
          }

          @Override
          public String dispatch(NotificationMessage message) {
            if (failure.get() != null) {
              throw failure.get();
            }
            deliveredTo.set(message.recipient());
            return "slack-ts-1";
          }
        };
    service =
        new NotificationService(
            List.of(slack),
            renderer,
            outbox,
            deliveryRepository,
            NotificationRetryPolicy.defaults(),
            262_144,
            0L,
            Clock.fixed(NOW, ZoneOffset.UTC),
            registry,
            new NotificationDedupeKeyFactory(),
            new NotificationDedupeWindowResolver(new NotificationDedupeProperties(), renderer),
            null,
            null,
            null,
            new ChatDestinationResolver(destinations));
    when(deliveryRepository.save(any(NotificationDelivery.class)))
        .thenAnswer(
            invocation -> {
              NotificationDelivery row = invocation.getArgument(0);
              rows.put(row.getDedupeKey(), row);
              return row;
            });
    when(deliveryRepository.findByTenantIdAndDedupeKey(any(), anyString()))
        .thenAnswer(invocation -> Optional.ofNullable(rows.get(invocation.getArgument(1))));
    when(renderer.render(any(UUID.class), anyString(), anyString(), anyString()))
        .thenReturn(new NotificationTemplateRenderer.RenderedNotificationTemplate("Title", "Body"));
  }

  private void send(String key) {
    service.send(
        tenant,
        "placeholder",
        NotificationChannel.SLACK,
        "task-assigned",
        "en",
        "{}",
        key,
        null,
        "TASK_ASSIGNED");
  }

  @Test
  void dispatchesToTheConfiguredDestinationAndRecordsTheProviderId() {
    ChatDestination destination =
        destinationService.create(tenant, UUID.randomUUID(), "SLACK", "Alerts", URL);

    send("ok");

    assertThat(deliveredTo.get()).isEqualTo(URL);
    assertThat(rows.values())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getStatus()).isEqualTo(NotificationDelivery.SENT);
              assertThat(row.getProviderMessageId()).isEqualTo("slack-ts-1");
              assertThat(row.getRecipient()).isEqualTo(URL);
            });
    destinationService.delete(tenant, UUID.randomUUID(), destination.id());
  }

  @Test
  void failsTheDeliveryVisiblyWhenTheDestinationWasDeletedOrDisabled() {
    ChatDestination destination =
        destinationService.create(tenant, UUID.randomUUID(), "SLACK", "Alerts", URL);
    destinationService.delete(tenant, UUID.randomUUID(), destination.id());
    send("deleted");
    assertThat(rows.values())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getStatus()).isEqualTo(NotificationDelivery.FAILED);
              assertThat(row.getLastError()).contains("recipient is empty");
            });

    ChatDestination second =
        destinationService.create(tenant, UUID.randomUUID(), "SLACK", "Ops", URL);
    destinationService.toggle(tenant, UUID.randomUUID(), second.id());
    send("disabled");
    assertThat(rows.values())
        .filteredOn(row -> row.getStatus().equals(NotificationDelivery.FAILED))
        .hasSize(2);
  }

  @Test
  void retriesA5xxWebhookResponseAndDeadLettersAPermanentRejection() {
    destinationService.create(tenant, UUID.randomUUID(), "SLACK", "Alerts", URL);
    failure.set(NotificationDeliveryException.retryable("SLACK_UNAVAILABLE", "HTTP 503"));
    send("retry");
    assertThat(rows.values())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getStatus()).isEqualTo(NotificationDelivery.RETRYING);
              assertThat(row.getNextAttemptAt()).isAfter(NOW);
            });

    failure.set(NotificationDeliveryException.permanent("SLACK_REJECTED", "invalid payload"));
    send("permanent");
    assertThat(rows.values())
        .filteredOn(row -> row.getStatus().equals(NotificationDelivery.FAILED))
        .hasSize(1);
  }
}
