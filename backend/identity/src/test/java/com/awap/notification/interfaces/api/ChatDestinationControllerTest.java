package com.awap.notification.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.ChatDestinationService;
import com.awap.notification.domain.ChatDestination;
import com.awap.notification.domain.NotificationChannel;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ChatDestinationControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String URL = "https://hooks.slack.com/services/T000/B000/very-secret";

  private final ChatDestinationService service = mock(ChatDestinationService.class);
  private final ChatDestinationController controller = new ChatDestinationController(service);
  private final ChatDestination destination =
      new ChatDestination(
          UUID.randomUUID(),
          TENANT,
          NotificationChannel.SLACK,
          "Alerts",
          URL,
          true,
          NOW,
          NOW,
          null);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void listsCreatesUpdatesTogglesDeletesAndTestsDestinations() {
    when(service.list(TENANT)).thenReturn(List.of(destination));
    var list = controller.list().getBody();
    assertThat(list).hasSize(1);
    assertThat(list.get(0).webhookMasked())
        .isEqualTo("https://hooks.slack.com/***")
        .doesNotContain("very-secret");

    when(service.create(TENANT, ACTOR, "SLACK", "Alerts", URL)).thenReturn(destination);
    var created =
        controller
            .create(
                new ChatDestinationController.ChatDestinationRequest(
                    null, "SLACK", "Alerts", URL, true))
            .getBody();
    assertThat(created).isNotNull();
    assertThat(created.webhookMasked()).doesNotContain("very-secret");

    when(service.update(TENANT, ACTOR, destination.id(), "SLACK", "Alerts", URL, false))
        .thenReturn(destination);
    assertThat(
            controller
                .update(
                    destination.id().toString(),
                    new ChatDestinationController.ChatDestinationRequest(
                        TENANT, "SLACK", "Alerts", URL, false))
                .getStatusCode()
                .value())
        .isEqualTo(200);
    when(service.toggle(TENANT, ACTOR, destination.id())).thenReturn(destination);
    assertThat(controller.toggle(destination.id().toString()).getBody()).isNotNull();
    assertThat(controller.delete(destination.id().toString()).getStatusCode().value())
        .isEqualTo(204);
    verify(service).delete(TENANT, ACTOR, destination.id());

    when(service.testConnection(TENANT, ACTOR, "SLACK", URL))
        .thenReturn(new ChatDestinationService.TestResult(true, "Connection succeeded."));
    var tested =
        controller
            .testConnection(new ChatDestinationController.TestConnectionRequest("SLACK", URL))
            .getBody();
    assertThat(tested).isNotNull();
    assertThat(tested.ok()).isTrue();
    when(service.testDestination(TENANT, ACTOR, destination.id()))
        .thenReturn(new ChatDestinationService.TestResult(false, "HTTP 500"));
    assertThat(controller.testDestination(destination.id().toString()).getBody().detail())
        .isEqualTo("HTTP 500");
  }

  @Test
  void rejectsATeamsUrlOnASlackHostWithValidationError() {
    when(service.testConnection(TENANT, ACTOR, "TEAMS", URL))
        .thenThrow(AwapException.validation("webhookUrl is not allowed for TEAMS."));
    assertThatThrownBy(
            () ->
                controller.testConnection(
                    new ChatDestinationController.TestConnectionRequest("TEAMS", URL)))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
  }

  @Test
  void rejectsNonAdminCallerForeignTenantAndMalformedId() {
    TenantContext.set(TENANT, ACTOR, "EMPLOYEE");
    assertThatThrownBy(() -> controller.list())
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
    assertThatThrownBy(
            () ->
                controller.create(
                    new ChatDestinationController.ChatDestinationRequest(
                        OTHER, "SLACK", "Alerts", URL, true)))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);
    assertThatThrownBy(() -> controller.delete("not-a-uuid"))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("must be a UUID");

    TenantContext.set(TENANT, ACTOR, "SYSTEM_ADMIN");
    when(service.create(OTHER, ACTOR, "SLACK", "Alerts", URL)).thenReturn(destination);
    assertThat(
            controller
                .create(
                    new ChatDestinationController.ChatDestinationRequest(
                        OTHER, "SLACK", "Alerts", URL, false))
                .getStatusCode()
                .value())
        .isEqualTo(201);
    verify(service).create(eq(OTHER), eq(ACTOR), any(), any(), any());
  }

  @Test
  void requiresAuthentication() {
    TenantContext.clear();
    assertThatThrownBy(() -> controller.list())
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.UNAUTHORIZED);
  }
}
