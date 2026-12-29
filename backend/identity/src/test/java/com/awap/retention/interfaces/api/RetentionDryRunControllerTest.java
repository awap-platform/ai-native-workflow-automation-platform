package com.awap.retention.interfaces.api;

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
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.TenantRetentionPolicy;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import com.awap.retention.interfaces.api.RetentionController.DryRunResponse;
import com.awap.retention.interfaces.api.RetentionController.RetentionPolicyResponse;
import com.awap.retention.interfaces.api.RetentionController.UpdateRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Policy admin surface and dry-run controller authorization and counts (issue 654). */
class RetentionDryRunControllerTest {

  private static final Instant NOW = Instant.parse("2026-12-29T03:30:00Z");
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ADMIN = UUID.randomUUID();

  private final RetentionPolicyRepository policies = mock(RetentionPolicyRepository.class);
  private final RetentionPurgeRepository purgeRepository = mock(RetentionPurgeRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final RetentionPolicyService service =
      new RetentionPolicyService(
          policies, purgeRepository, audit, Clock.fixed(NOW, ZoneOffset.UTC));
  private final RetentionController controller = new RetentionController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ADMIN, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void dryRunReturnsCountsPerClassForATenantAdmin() {
    when(policies.findOverrides(TENANT)).thenReturn(Map.of(RetentionDataClass.TASK, 30));
    when(purgeRepository.countEligible(any(), eq(TENANT), any())).thenReturn(4);

    DryRunResponse response = controller.dryRun(null);

    assertThat(response.tenantId()).isEqualTo(TENANT);
    assertThat(response.generatedAt()).isEqualTo(NOW);
    assertThat(response.classes()).hasSize(RetentionDataClass.values().length);
    RetentionController.ClassCountResponse task =
        response.classes().stream()
            .filter(entry -> entry.dataClass().equals("TASK"))
            .findFirst()
            .orElseThrow();
    assertThat(task.retentionDays()).isEqualTo(30);
    assertThat(task.defaultRetentionDays()).isEqualTo(365);
    assertThat(task.cutoff()).isEqualTo(NOW.minusSeconds(30 * 86_400L));
    assertThat(task.eligibleCount()).isEqualTo(4);
    RetentionController.ClassCountResponse logs =
        response.classes().stream()
            .filter(entry -> entry.dataClass().equals("EXECUTION_LOG"))
            .findFirst()
            .orElseThrow();
    assertThat(logs.retentionDays()).isEqualTo(7);
    assertThat(logs.cutoff()).isEqualTo(NOW.minusSeconds(7 * 86_400L));
  }

  @Test
  void dryRunRejectsANonAdminCallerAndAForeignTenant() {
    TenantContext.set(TENANT, ADMIN, "EMPLOYEE");
    assertThatThrownBy(() -> controller.dryRun(null))
        .isInstanceOf(AwapException.class)
        .satisfies(
            error ->
                assertThat(((AwapException) error).errorCode()).isEqualTo(ErrorCode.FORBIDDEN));

    TenantContext.set(TENANT, ADMIN, "TENANT_ADMIN");
    assertThatThrownBy(() -> controller.dryRun(OTHER_TENANT))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Access denied");
    assertThatThrownBy(() -> controller.policies(OTHER_TENANT))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Access denied");
  }

  @Test
  void listsEffectivePoliciesMergingStoredOverridesWithDefaults() {
    when(policies.findByTenant(TENANT))
        .thenReturn(
            List.of(new TenantRetentionPolicy(TENANT, RetentionDataClass.TASK, 30, ADMIN, NOW)));

    List<RetentionPolicyResponse> response = controller.policies(null);

    assertThat(response).hasSize(RetentionDataClass.values().length);
    assertThat(response)
        .filteredOn(entry -> entry.dataClass().equals("TASK"))
        .singleElement()
        .satisfies(
            entry -> {
              assertThat(entry.retentionDays()).isEqualTo(30);
              assertThat(entry.defaultRetentionDays()).isEqualTo(365);
            });
    assertThat(response)
        .filteredOn(entry -> entry.dataClass().equals("ATTACHMENT"))
        .singleElement()
        .satisfies(entry -> assertThat(entry.retentionDays()).isEqualTo(365));
  }

  @Test
  void updateStoresTheOverrideAndRecordsTheOldAndNewWindow() {
    when(policies.find(TENANT, RetentionDataClass.TASK))
        .thenReturn(
            Optional.of(
                new TenantRetentionPolicy(TENANT, RetentionDataClass.TASK, 30, ADMIN, NOW)));

    RetentionPolicyResponse response = controller.update("task", null, new UpdateRequest(90));

    assertThat(response.dataClass()).isEqualTo("TASK");
    assertThat(response.retentionDays()).isEqualTo(90);
    ArgumentCaptor<TenantRetentionPolicy> stored =
        ArgumentCaptor.forClass(TenantRetentionPolicy.class);
    verify(policies).upsert(stored.capture());
    assertThat(stored.getValue().tenantId()).isEqualTo(TENANT);
    assertThat(stored.getValue().dataClass()).isEqualTo(RetentionDataClass.TASK);
    assertThat(stored.getValue().retentionDays()).isEqualTo(90);
    assertThat(stored.getValue().updatedBy()).isEqualTo(ADMIN);
    assertThat(stored.getValue().updatedAt()).isEqualTo(NOW);
    ArgumentCaptor<OrganizationAuditEvent> event =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(event.capture());
    assertThat(event.getValue().getEntityType()).isEqualTo("RETENTION_POLICY");
    assertThat(event.getValue().getAction()).isEqualTo("RETENTION_POLICY_UPDATED");
    assertThat(event.getValue().getOldValue()).isEqualTo("30");
    assertThat(event.getValue().getNewValue()).isEqualTo("90");
    assertThat(event.getValue().getActorId()).isEqualTo(ADMIN);
  }

  @Test
  void updateUsesTheDefaultAsOldValueWhenNoOverrideExistsAndValidatesInput() {
    when(policies.find(TENANT, RetentionDataClass.FORM_SUBMISSION)).thenReturn(Optional.empty());
    controller.update("FORM_SUBMISSION", null, new UpdateRequest(200));
    ArgumentCaptor<OrganizationAuditEvent> event =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(event.capture());
    assertThat(event.getValue().getOldValue()).isEqualTo("365");
    assertThat(event.getValue().getNewValue()).isEqualTo("200");

    assertThatThrownBy(() -> controller.update("TASK", null, new UpdateRequest(0)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("between 1 and 3650");
    assertThatThrownBy(() -> controller.update("TASK", null, new UpdateRequest(null)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("required");
    assertThatThrownBy(() -> controller.update("BOGUS", null, new UpdateRequest(10)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not supported");
    assertThatThrownBy(() -> controller.update(" ", null, new UpdateRequest(10)))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("required");
  }

  @Test
  void rejectsAnUnauthenticatedCaller() {
    TenantContext.clear();
    assertThatThrownBy(() -> controller.dryRun(null))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Authentication is required");
  }
}
