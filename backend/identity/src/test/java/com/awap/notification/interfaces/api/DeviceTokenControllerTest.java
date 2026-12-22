package com.awap.notification.interfaces.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.DeviceTokenService;
import com.awap.notification.application.DeviceTokenService.DeviceTokenView;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DeviceTokenControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID CALLER = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");
  private static final String TOKEN = "fcm-token-abcdefghijklmnop123456";

  private final DeviceTokenService service = mock(DeviceTokenService.class);
  private final DeviceTokenController controller = new DeviceTokenController(service);
  private final DeviceTokenView view =
      new DeviceTokenView(UUID.randomUUID(), "ANDROID", "***3456", NOW, NOW, null);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, CALLER, "EMPLOYEE");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void registersListsRefreshesAndRevokesTheCallersTokens() {
    when(service.register(TENANT, CALLER, "ANDROID", TOKEN)).thenReturn(view);
    when(service.list(TENANT, CALLER)).thenReturn(List.of(view));
    when(service.refresh(TENANT, CALLER, "ANDROID", TOKEN)).thenReturn(view);

    var registered =
        controller.register(new DeviceTokenController.DeviceTokenRequest("ANDROID", TOKEN));
    assertThat(registered.getStatusCode().value()).isEqualTo(201);
    assertThat(registered.getBody()).isEqualTo(view);
    assertThat(registered.getBody().tokenMasked()).doesNotContain(TOKEN);
    assertThat(controller.list().getBody()).containsExactly(view);
    assertThat(
            controller
                .refresh(new DeviceTokenController.DeviceTokenRequest("ANDROID", TOKEN))
                .getStatusCode()
                .value())
        .isEqualTo(200);
    assertThat(controller.revoke(view.id().toString()).getStatusCode().value()).isEqualTo(204);
    verify(service).revoke(TENANT, CALLER, view.id());
  }

  @Test
  void returnsTheSameNotFoundShapeForAnotherUsersTokenId() {
    UUID foreignId = UUID.randomUUID();
    doThrow(AwapException.notFound("Device token not found."))
        .when(service)
        .revoke(eq(TENANT), eq(CALLER), eq(foreignId));

    assertThatThrownBy(() -> controller.revoke(foreignId.toString()))
        .isInstanceOf(AwapException.class)
        .satisfies(
            ex -> {
              AwapException awap = (AwapException) ex;
              assertThat(awap.status().value()).isEqualTo(404);
              assertThat(awap.getMessage()).isEqualTo("Device token not found.");
            });
    assertThatThrownBy(() -> controller.revoke("not-a-uuid"))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThat(OTHER).isNotEqualTo(CALLER);
  }

  @Test
  void requiresAuthentication() {
    TenantContext.clear();
    assertThatThrownBy(
            () ->
                controller.register(new DeviceTokenController.DeviceTokenRequest("ANDROID", TOKEN)))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.UNAUTHORIZED);
    verify(service, org.mockito.Mockito.never()).register(any(), any(), any(), any());
  }
}
