package com.awap.notification.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.notification.application.NotificationPreferenceService.PreferenceEntry;
import com.awap.notification.domain.NotificationCategory;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.NotificationPreference;
import com.awap.notification.infrastructure.NotificationPreferenceRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NotificationPreferenceServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");

  private final NotificationPreferenceRepository repository =
      mock(NotificationPreferenceRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final NotificationPreferenceService service =
      new NotificationPreferenceService(
          repository, audit, registry, Clock.fixed(NOW, ZoneOffset.UTC));

  @BeforeEach
  void setUp() {
    when(repository.findByTenantId(TENANT)).thenReturn(List.of());
  }

  @Test
  void returnsDocumentedDefaultsWhenNoRowExists() {
    List<PreferenceEntry> defaults = service.defaults();
    assertThat(defaults).hasSize(10);
    assertThat(defaults)
        .contains(
            new PreferenceEntry("SECURITY", "EMAIL", true),
            new PreferenceEntry("SLA", "WEB", true),
            new PreferenceEntry("TASK", "EMAIL", true),
            new PreferenceEntry("WORKFLOW", "WEB", true),
            new PreferenceEntry("SYSTEM", "EMAIL", true));
    assertThat(service.overrides(TENANT)).isEmpty();
    assertThat(service.enabledChannels(TENANT, NotificationCategory.TASK))
        .containsExactlyInAnyOrder(NotificationChannel.EMAIL, NotificationChannel.WEB);
    verify(repository, times(1)).findByTenantId(TENANT);
    service.enabledChannels(TENANT, NotificationCategory.TASK);
    verify(repository, times(1)).findByTenantId(TENANT);
  }

  @Test
  void savesAndReadsATenantOverrideForOneCategoryAndChannelAndInvalidatesCache() {
    service.overrides(TENANT);
    List<NotificationPreference> saved =
        service.update(
            TENANT,
            ACTOR,
            List.of(
                new PreferenceEntry("TASK", "SMS", true),
                new PreferenceEntry("TASK", "EMAIL", false)));
    assertThat(saved).hasSize(2);
    assertThat(saved).allSatisfy(row -> assertThat(row.userId()).isNull());
    ArgumentCaptor<List<NotificationPreference>> stored = ArgumentCaptor.forClass(List.class);
    verify(repository).replaceForTenant(eq(TENANT), stored.capture(), eq(NOW));
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("NOTIFICATION_PREFERENCES_UPDATED");
    assertThat(audited.getValue().getNewValue()).contains("TASK:SMS=true");

    when(repository.findByTenantId(TENANT)).thenReturn(saved);
    assertThat(service.enabledChannels(TENANT, NotificationCategory.TASK))
        .containsExactlyInAnyOrder(NotificationChannel.SMS, NotificationChannel.WEB);
    verify(repository, times(2)).findByTenantId(TENANT);
  }

  @Test
  void rejectsUnknownCategoryOrChannelBlankInputAndDuplicateEntries() {
    assertThatThrownBy(
            () ->
                service.update(TENANT, ACTOR, List.of(new PreferenceEntry("NOPE", "EMAIL", true))))
        .isInstanceOf(AwapException.class)
        .extracting(ex -> ((AwapException) ex).errorCode())
        .isEqualTo(ErrorCode.VALIDATION_FAILED);
    assertThatThrownBy(
            () -> service.update(TENANT, ACTOR, List.of(new PreferenceEntry("TASK", "FAX", true))))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("channel is not supported");
    assertThatThrownBy(
            () -> service.update(TENANT, ACTOR, List.of(new PreferenceEntry(" ", "EMAIL", true))))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("category is required");
    assertThatThrownBy(
            () -> service.update(TENANT, ACTOR, List.of(new PreferenceEntry("TASK", "", true))))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("channel is required");
    assertThatThrownBy(() -> service.update(TENANT, ACTOR, List.of()))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("must not be empty");
    assertThatThrownBy(() -> service.update(TENANT, ACTOR, null)).isInstanceOf(AwapException.class);
    assertThatThrownBy(
            () -> service.update(TENANT, ACTOR, java.util.Arrays.asList((PreferenceEntry) null)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("preference entry is required");
    assertThatThrownBy(
            () ->
                service.update(
                    TENANT,
                    ACTOR,
                    List.of(
                        new PreferenceEntry("TASK", "EMAIL", true),
                        new PreferenceEntry("TASK", "EMAIL", false))))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Duplicate preference");
  }

  @Test
  void rejectsDisablingMandatorySecurityCategory() {
    assertThatThrownBy(
            () ->
                service.update(
                    TENANT, ACTOR, List.of(new PreferenceEntry("SECURITY", "EMAIL", false))))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Security notifications cannot be disabled");
    verify(repository, org.mockito.Mockito.never()).replaceForTenant(any(), any(), any());
  }

  @Test
  void ignoresOverridesForOtherCategoriesAndProvidesIdTimestampConvenienceConstructor() {
    NotificationPreference row =
        new NotificationPreference(
            TENANT, null, NotificationCategory.TASK, NotificationChannel.SMS, true, NOW);
    assertThat(row.id()).isNotNull();
    assertThat(row.updatedAt()).isEqualTo(NOW);
    when(repository.findByTenantId(TENANT))
        .thenReturn(
            List.of(
                new NotificationPreference(
                    UUID.randomUUID(),
                    TENANT,
                    null,
                    NotificationCategory.SLA,
                    NotificationChannel.SMS,
                    true,
                    NOW)));
    assertThat(service.enabledChannels(TENANT, NotificationCategory.TASK))
        .containsExactlyInAnyOrder(NotificationChannel.EMAIL, NotificationChannel.WEB);
  }

  @Test
  void mandatoryCategoryStillHasAChannelWhenEverythingIsDisabled() {
    when(repository.findByTenantId(TENANT))
        .thenReturn(
            List.of(
                new NotificationPreference(
                    UUID.randomUUID(),
                    TENANT,
                    null,
                    NotificationCategory.SECURITY,
                    NotificationChannel.EMAIL,
                    false,
                    NOW),
                new NotificationPreference(
                    UUID.randomUUID(),
                    TENANT,
                    null,
                    NotificationCategory.SECURITY,
                    NotificationChannel.WEB,
                    false,
                    NOW)));
    assertThat(service.enabledChannels(TENANT, NotificationCategory.SECURITY))
        .containsExactly(NotificationChannel.EMAIL);
  }
}
