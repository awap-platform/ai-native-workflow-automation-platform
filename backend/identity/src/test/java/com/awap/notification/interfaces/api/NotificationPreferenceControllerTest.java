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
import com.awap.notification.application.NotificationPreferenceService;
import com.awap.notification.application.NotificationPreferenceService.PreferenceEntry;
import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationPreference;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class NotificationPreferenceControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();

  private final NotificationPreferenceService service = mock(NotificationPreferenceService.class);
  private final NotificationPreferenceController controller =
      new NotificationPreferenceController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void returnsAndUpdatesPreferencesForTheTenantAdmin() {
    when(service.defaults()).thenReturn(List.of(new PreferenceEntry("TASK", "EMAIL", true)));
    when(service.overrides(TENANT))
        .thenReturn(
            List.of(
                new NotificationPreference(
                    UUID.randomUUID(),
                    TENANT,
                    null,
                    NotificationCategory.TASK,
                    NotificationChannel.SMS,
                    true,
                    Instant.parse("2026-06-01T09:00:00Z"))));

    NotificationPreferenceController.NotificationPreferencesResponse response =
        controller.get().getBody();
    assertThat(response).isNotNull();
    assertThat(response.tenantId()).isEqualTo(TENANT);
    assertThat(response.defaults()).containsExactly(new PreferenceEntry("TASK", "EMAIL", true));
    assertThat(response.preferences()).containsExactly(new PreferenceEntry("TASK", "SMS", true));

    controller.update(
        new NotificationPreferenceController.NotificationPreferencesRequest(
            null, List.of(new PreferenceEntry("TASK", "SMS", true))));
    verify(service).update(TENANT, ACTOR, List.of(new PreferenceEntry("TASK", "SMS", true)));
  }

  @Test
  void rejectsANonAdminCallerAndAForeignTenantId() {
    TenantContext.set(TENANT, ACTOR, "EMPLOYEE");
    assertThatThrownBy(() -> controller.get())
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
    assertThatThrownBy(
            () ->
                controller.update(
                    new NotificationPreferenceController.NotificationPreferencesRequest(
                        OTHER, List.of(new PreferenceEntry("TASK", "EMAIL", true)))))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.FORBIDDEN);

    TenantContext.set(TENANT, ACTOR, "SYSTEM_ADMIN");
    when(service.defaults()).thenReturn(List.of());
    when(service.overrides(OTHER)).thenReturn(List.of());
    controller.update(
        new NotificationPreferenceController.NotificationPreferencesRequest(
            OTHER, List.of(new PreferenceEntry("TASK", "EMAIL", true))));
    verify(service).update(eq(OTHER), eq(ACTOR), any());
  }

  @Test
  void requiresAuthentication() {
    TenantContext.clear();
    assertThatThrownBy(() -> controller.get())
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.UNAUTHORIZED);
  }
}
