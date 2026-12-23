package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.infrastructure.ChatDestinationRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;

class ChatDestinationServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String SLACK_URL = "https://hooks.slack.com/services/T000/B000/secret";
  private static final String TEAMS_URL = "https://acme.webhook.office.com/webhookb2/abc-def";
  private static final String IP_URL = "https://127.0.0.1/services/secret";
  private static final String USERINFO_URL =
      "https://user:pass@hooks.slack.com/services/T000/B000/secret";

  private final ChatDestinationRepository repository = mock(ChatDestinationRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final WebhookProbe probe = mock(WebhookProbe.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final MutableClock clock = new MutableClock(NOW);
  private final ChatDestinationService service =
      new ChatDestinationService(repository, audit, probe, registry, clock);

  @BeforeEach
  void setUp() {
    when(audit.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
  }

  @Test
  void constructsWithTheAutowirableSystemClockConstructor() {
    ChatDestinationService defaultClock =
        new ChatDestinationService(repository, audit, probe, registry, "");
    when(repository.findByTenantId(TENANT)).thenReturn(List.of());
    assertThat(defaultClock.list(TENANT)).isEmpty();
  }

  @Test
  void testHttpHostSeamAllowsOnlyConfiguredHostsAndStaysDisabledByDefault() {
    ChatDestinationService production =
        new ChatDestinationService(
            repository, audit, probe, registry, Clock.fixed(NOW, ZoneOffset.UTC));
    assertThatThrownBy(
            () ->
                production.create(
                    TENANT, ACTOR, "TEAMS", "Ops", "http://fake-webhook:9099/webhook"))
        .isInstanceOf(AwapException.class);

    ChatDestinationService seam =
        new ChatDestinationService(
            repository,
            audit,
            probe,
            registry,
            Clock.fixed(NOW, ZoneOffset.UTC),
            java.util.Set.of("fake-webhook"));
    ChatDestination allowed =
        seam.create(TENANT, ACTOR, "TEAMS", "Ops", "http://fake-webhook:9099/webhook");
    assertThat(allowed.webhookUrl()).isEqualTo("http://fake-webhook:9099/webhook");
    for (String rejected :
        List.of(
            "http://user:pass@fake-webhook:9099/webhook",
            "http://127.0.0.1:9099/webhook",
            "ftp://fake-webhook/webhook")) {
      assertThatThrownBy(() -> seam.create(TENANT, ACTOR, "SLACK", "Alerts", rejected))
          .isInstanceOf(AwapException.class);
    }
    ChatDestinationService stringSeam =
        new ChatDestinationService(
            repository, audit, probe, registry, " fake-webhook , localhost ");
    assertThat(stringSeam.create(TENANT, ACTOR, "TEAMS", "Local", "http://localhost:9099/webhook"))
        .isNotNull();
    ChatDestinationService blankSeam =
        new ChatDestinationService(repository, audit, probe, registry, " ");
    assertThat(blankSeam).isNotNull();
  }

  @Test
  void createsASlackDestinationWithAnAllowlistedUrlAndMasksItInResponsesAndAudit() {
    ChatDestination created = service.create(TENANT, ACTOR, " slack ", "  Alerts ", SLACK_URL);

    assertThat(created.channel()).isEqualTo(NotificationChannel.SLACK);
    assertThat(created.name()).isEqualTo("Alerts");
    assertThat(created.enabled()).isTrue();
    verify(repository).insert(created, ACTOR);
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("CHAT_DESTINATION_CREATED");
    assertThat(audited.getValue().getNewValue())
        .contains("https://hooks.slack.com/***")
        .doesNotContain("secret")
        .doesNotContain(SLACK_URL);
    assertThat(ChatDestinationService.mask(SLACK_URL))
        .isEqualTo("https://hooks.slack.com/***")
        .doesNotContain("secret");
    assertThat(
            registry
                .get(ChatDestinationService.CHANGED_METRIC)
                .tag("action", "created")
                .tag("channel", "SLACK")
                .counter()
                .count())
        .isEqualTo(1);
  }

  @Test
  void rejectsHttpUserinfoPortLookalikeHostIpLiteralAndMalformedUrls() {
    for (String invalid :
        List.of(
            "http://hooks.slack.com/services/x",
            USERINFO_URL,
            "https://hooks.slack.com:8443/services/x",
            "https://evil-hooks.slack.com/services/x",
            "https://hooks.slack.com.evil.example/x",
            IP_URL,
            "not a uri",
            "https://hooks.slack.com",
            "")) {
      assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", "Alerts", invalid))
          .isInstanceOf(AwapException.class)
          .extracting(ex -> ((AwapException) ex).errorCode())
          .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
    assertThatThrownBy(
            () ->
                service.create(
                    TENANT,
                    ACTOR,
                    "SLACK",
                    "Alerts",
                    "https://hooks.slack.com/" + "a".repeat(2048)))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", "Alerts", null))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("webhookUrl is required");
  }

  @Test
  void rejectsAnUnknownChannelAndBlankOrTooLongName() {
    for (String channel : List.of("", "FAX", "EMAIL")) {
      assertThatThrownBy(() -> service.create(TENANT, ACTOR, channel, "Alerts", SLACK_URL))
          .isInstanceOf(AwapException.class)
          .hasMessageContaining("channel");
    }
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", "  ", SLACK_URL))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("name is required");
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", "n".repeat(121), SLACK_URL))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("name is too long");
  }

  @Test
  void mapsADuplicateNameConflictOnCreateAndUpdate() {
    org.mockito.Mockito.doThrow(
            new DataIntegrityViolationException("uq_chat_destinations_tenant_name"))
        .when(repository)
        .insert(any(), any());
    assertThatThrownBy(() -> service.create(TENANT, ACTOR, "SLACK", "Alerts", SLACK_URL))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_CONFLICT);

    ChatDestination existing = destination();
    when(repository.findByIdAndTenantId(existing.id(), TENANT)).thenReturn(Optional.of(existing));
    org.mockito.Mockito.doThrow(new DataIntegrityViolationException("duplicate"))
        .when(repository)
        .update(any(), any());
    assertThatThrownBy(
            () -> service.update(TENANT, ACTOR, existing.id(), "TEAMS", "Ops", TEAMS_URL, true))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_CONFLICT);
  }

  @Test
  void listsUpdatesTogglesDeletesAndRejectsForeignDestinationIds() {
    ChatDestination existing = destination();
    when(repository.findByTenantId(TENANT)).thenReturn(List.of(existing));
    assertThat(service.list(TENANT)).containsExactly(existing);

    when(repository.findByIdAndTenantId(existing.id(), TENANT)).thenReturn(Optional.of(existing));
    ChatDestination updated =
        service.update(TENANT, ACTOR, existing.id(), "teams", "Ops", TEAMS_URL, false);
    assertThat(updated.channel()).isEqualTo(NotificationChannel.TEAMS);
    assertThat(updated.name()).isEqualTo("Ops");
    assertThat(updated.enabled()).isFalse();
    verify(repository).update(updated, ACTOR);

    ChatDestination toggled = service.toggle(TENANT, ACTOR, existing.id());
    assertThat(toggled.enabled()).isFalse();
    service.delete(TENANT, ACTOR, existing.id());
    verify(repository).softDelete(eq(existing.id()), eq(TENANT), eq(ACTOR), eq(NOW));

    UUID foreignId = UUID.randomUUID();
    when(repository.findByIdAndTenantId(foreignId, TENANT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.toggle(TENANT, ACTOR, foreignId))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND);
    assertThatThrownBy(() -> service.delete(TENANT, ACTOR, foreignId))
        .isInstanceOf(AwapException.class)
        .hasMessage("Chat destination not found.");
    assertThatThrownBy(
            () ->
                service.update(
                    TENANT, ACTOR, UUID.randomUUID(), "SLACK", "Alerts", SLACK_URL, true))
        .isInstanceOf(AwapException.class);
    verify(repository, never()).insert(any(), eq(OTHER));
  }

  @Test
  void probesAConnectionSucceedsOn2xxFailsOnNon2xxAndClassifiesProbeErrors() {
    when(probe.probe(SLACK_URL)).thenReturn(204);
    ChatDestinationService.TestResult ok =
        service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL);
    assertThat(ok.ok()).isTrue();
    assertThat(ok.detail()).contains("succeeded");

    when(probe.probe(SLACK_URL)).thenReturn(500);
    ChatDestinationService.TestResult failed =
        service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL);
    assertThat(failed.ok()).isFalse();
    assertThat(failed.detail()).contains("HTTP 500");

    when(probe.probe(SLACK_URL)).thenThrow(new IllegalStateException("boom"));
    ChatDestinationService.TestResult thrown =
        service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL);
    assertThat(thrown.ok()).isFalse();
    assertThat(thrown.detail()).contains("HTTP 0");

    assertThatThrownBy(() -> service.testConnection(TENANT, ACTOR, "TEAMS", SLACK_URL))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not allowed for TEAMS");
    assertThat(
            registry
                .get(ChatDestinationService.PROBE_METRIC)
                .tag("result", "failed")
                .counter()
                .count())
        .isEqualTo(2);
  }

  @Test
  void testsAStoredDestinationAndEnforcesThePerUserProbeRateLimit() {
    ChatDestination existing = destination();
    when(repository.findByIdAndTenantId(existing.id(), TENANT)).thenReturn(Optional.of(existing));
    when(probe.probe(SLACK_URL)).thenReturn(200);
    assertThat(service.testDestination(TENANT, ACTOR, existing.id()).ok()).isTrue();

    for (int i = 0; i < 4; i++) {
      service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL);
    }
    assertThatThrownBy(() -> service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> {
              AwapException awap = (AwapException) ex;
              assertThat(awap.errorCode()).isEqualTo(ErrorCode.QUOTA_EXCEEDED);
              assertThat(awap.status().value()).isEqualTo(429);
            });
    clock.advanceSeconds(61);
    assertThat(service.testConnection(TENANT, ACTOR, "SLACK", SLACK_URL).ok()).isTrue();
  }

  @Test
  void knowsHowToMaskMalformedAndHostlessUrlsAndDetectsDeletedDestinations() {
    assertThat(destination().deleted()).isFalse();
    assertThat(
            new ChatDestination(
                UUID.randomUUID(),
                TENANT,
                NotificationChannel.SLACK,
                "Deleted",
                SLACK_URL,
                false,
                NOW,
                NOW,
                NOW))
        .satisfies(row -> assertThat(row.deleted()).isTrue());
    assertThat(ChatDestinationService.mask("not a uri")).isEqualTo("***");
    assertThat(ChatDestinationService.mask("https://")).isEqualTo("***");
  }

  private static ChatDestination destination() {
    return new ChatDestination(
        UUID.randomUUID(),
        TENANT,
        NotificationChannel.SLACK,
        "Alerts",
        SLACK_URL,
        true,
        NOW,
        NOW,
        null);
  }

  static final class MutableClock extends Clock {
    private Instant instant;

    MutableClock(Instant instant) {
      this.instant = instant;
    }

    void advanceSeconds(long seconds) {
      instant = instant.plusSeconds(seconds);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return instant;
    }
  }
}
