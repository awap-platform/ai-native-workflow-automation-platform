package com.awap.notification.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.awap.common.api.AwapException;
import com.awap.notification.application.ChatDestinationResolver;
import com.awap.notification.application.ChatDestinationService;
import com.awap.notification.application.DeviceTokenProtector;
import com.awap.notification.application.WebhookProbe;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.InetSocketAddress;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** PostgreSQL RLS, unique name and resolver checks for chat destinations (issue 634). */
@Testcontainers(disabledWithoutDocker = true)
class ChatDestinationIT {

  @Container
  static final PostgreSQLContainer<?> POSTGRES =
      new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("awap");

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String URL = "https://hooks.slack.com/services/T000/B000/secret";
  private static JdbcTemplate admin;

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

  @Test
  void persistsDestinationsUnderRlsAndUniqueNameAndResolvesActiveWebhooks() {
    ChatDestinationRepository repository =
        new ChatDestinationRepository(admin, new DeviceTokenProtector("chat-it-key"));
    OrganizationAuditEventRepository audit = mock(OrganizationAuditEventRepository.class);
    ChatDestinationService service =
        new ChatDestinationService(
            repository,
            audit,
            mock(WebhookProbe.class),
            new SimpleMeterRegistry(),
            Clock.fixed(NOW, ZoneOffset.UTC));
    ChatDestinationResolver resolver = new ChatDestinationResolver(repository);

    assertThat(resolver.resolve(TENANT, NotificationChannel.EMAIL)).isEmpty();
    assertThat(resolver.resolve(TENANT, NotificationChannel.SLACK)).isEmpty();
    ChatDestination created = service.create(TENANT, ACTOR, "SLACK", "Alerts", URL);
    assertThat(resolver.resolve(TENANT, NotificationChannel.SLACK)).contains(URL);
    assertThat(service.list(TENANT))
        .singleElement()
        .satisfies(row -> assertThat(row.webhookUrl()).isEqualTo(URL));
    assertThat(service.list(UUID.randomUUID())).isEmpty();

    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", " alerts ", URL))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("already exists");
    ChatDestination updated =
        service.update(
            TENANT,
            ACTOR,
            created.id(),
            "TEAMS",
            "Operations",
            "https://acme.webhook.office.com/webhookb2/abc",
            true);
    assertThat(repository.findByIdAndTenantId(created.id(), TENANT))
        .isPresent()
        .get()
        .satisfies(row -> assertThat(row.name()).isEqualTo("Operations"));
    assertThat(repository.findByIdAndTenantId(created.id(), UUID.randomUUID())).isEmpty();
    assertThat(updated.channel()).isEqualTo(NotificationChannel.TEAMS);
    assertThat(resolver.resolve(TENANT, NotificationChannel.SLACK)).isEmpty();
    assertThat(resolver.resolve(TENANT, NotificationChannel.TEAMS))
        .contains("https://acme.webhook.office.com/webhookb2/abc");

    ChatDestination toggled = service.toggle(TENANT, ACTOR, created.id());
    assertThat(toggled.enabled()).isFalse();
    assertThat(resolver.resolve(TENANT, NotificationChannel.TEAMS)).isEmpty();
    service.toggle(TENANT, ACTOR, created.id());
    service.delete(TENANT, ACTOR, created.id());
    assertThat(resolver.resolve(TENANT, NotificationChannel.TEAMS)).isEmpty();
    assertThat(repository.findByIdAndTenantId(created.id(), TENANT)).isEmpty();

    Integer policies =
        admin.queryForObject(
            "SELECT count(*) FROM pg_policies WHERE tablename = 'chat_destinations'"
                + " AND policyname = 'chat_destinations_isolation'",
            Integer.class);
    assertThat(policies).isEqualTo(1);
    Boolean rls =
        admin.queryForObject(
            "SELECT relrowsecurity FROM pg_class WHERE relname = 'chat_destinations'",
            Boolean.class);
    assertThat(rls).isTrue();
    admin.update(
        "INSERT INTO chat_destinations (id, tenant_id, channel, name, webhook_ciphertext, enabled,"
            + " created_at, updated_at) VALUES (?, ?, 'SLACK', 'Raw', 'cipher', TRUE, ?, ?)",
        UUID.randomUUID(),
        UUID.randomUUID(),
        Timestamp.from(NOW),
        Timestamp.from(NOW));
    List<ChatDestination> all = repository.findByTenantId(TENANT);
    assertThat(all).isEmpty();
  }

  @Test
  void httpProbeSucceedsAgainstAStubbedLocalEndpointAndHandlesInvalidUrls() throws Exception {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/hook",
        exchange -> {
          exchange.sendResponseHeaders(204, -1);
          exchange.close();
        });
    server.start();
    try {
      WebhookProbe.HttpWebhookProbe probe = new WebhookProbe.HttpWebhookProbe();
      assertThat(probe.probe("http://127.0.0.1:" + server.getAddress().getPort() + "/hook"))
          .isEqualTo(204);
      assertThat(probe.probe("not a valid uri")).isZero();
      Thread.currentThread().interrupt();
      try {
        assertThat(probe.probe("http://127.0.0.1:1/hook")).isZero();
      } finally {
        Thread.interrupted();
      }
    } finally {
      server.stop(0);
    }
  }
}
