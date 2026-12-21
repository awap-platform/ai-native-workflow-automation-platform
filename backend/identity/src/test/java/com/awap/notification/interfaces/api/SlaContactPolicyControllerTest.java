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
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.SlaContactPolicyService;
import com.awap.notification.domain.SlaContactPolicy;
import com.awap.notification.infrastructure.SlaContactPolicyRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** Admin SLA contact policy endpoint and its validation branches (issue 628). */
class SlaContactPolicyControllerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final UUID ACTOR = UUID.randomUUID();
  private static final Instant NOW = Instant.parse("2026-06-01T09:00:00Z");

  private final SlaContactPolicyRepository repository = mock(SlaContactPolicyRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final OrganizationAuditEventRepository audit =
      mock(OrganizationAuditEventRepository.class);
  private final SlaContactPolicyService service =
      new SlaContactPolicyService(
          repository, users, audit, new ObjectMapper(), Clock.fixed(NOW, ZoneOffset.UTC));
  private final SlaContactPolicyController controller = new SlaContactPolicyController(service);

  @BeforeEach
  void setUp() {
    TenantContext.set(TENANT, ACTOR, "TENANT_ADMIN");
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  private User activeUser(UUID id) {
    User user = mock(User.class);
    when(user.getId()).thenReturn(id);
    when(user.getEmail()).thenReturn("contact@example.com");
    when(user.isDeleted()).thenReturn(false);
    return user;
  }

  @Test
  void readsTheDefaultPolicyWhenNothingIsConfigured() {
    when(repository.findByTenantId(TENANT)).thenReturn(Optional.empty());

    SlaContactPolicyController.SlaContactPolicyResponse response = controller.get().getBody();

    assertThat(response).isNotNull();
    assertThat(response.tenantId()).isEqualTo(TENANT);
    assertThat(response.recipientUserIds()).isEmpty();
    assertThat(response.channel()).isNull();
    assertThat(response.updatedAt()).isNull();
  }

  @Test
  void createsReadsAndUpdatesTheContactPolicy() {
    UUID first = UUID.randomUUID();
    UUID second = UUID.randomUUID();
    User firstUser = activeUser(first);
    User secondUser = activeUser(second);
    when(users.findByIdAndTenantId(first, TENANT)).thenReturn(Optional.of(firstUser));
    when(users.findByIdAndTenantId(second, TENANT)).thenReturn(Optional.of(secondUser));

    SlaContactPolicyController.SlaContactPolicyResponse created =
        controller
            .update(
                new SlaContactPolicyController.SlaContactPolicyRequest(
                    TENANT, List.of(first, second), "EMAIL"))
            .getBody();
    assertThat(created).isNotNull();
    assertThat(created.recipientUserIds()).containsExactly(first, second);
    assertThat(created.channel()).isEqualTo("EMAIL");
    assertThat(created.updatedAt()).isEqualTo(NOW);

    ArgumentCaptor<SlaContactPolicy> stored = ArgumentCaptor.forClass(SlaContactPolicy.class);
    verify(repository).upsert(stored.capture());
    assertThat(stored.getValue().updatedBy()).isEqualTo(ACTOR);
    ArgumentCaptor<OrganizationAuditEvent> audited =
        ArgumentCaptor.forClass(OrganizationAuditEvent.class);
    verify(audit).save(audited.capture());
    assertThat(audited.getValue().getAction()).isEqualTo("SLA_CONTACT_POLICY_UPDATED");
    assertThat(audited.getValue().getNewValue()).contains("\"recipientCount\":2");

    when(repository.findByTenantId(TENANT)).thenReturn(Optional.of(stored.getValue()));
    SlaContactPolicyController.SlaContactPolicyResponse read = controller.get().getBody();
    assertThat(read).isNotNull();
    assertThat(read.recipientUserIds()).containsExactly(first, second);

    SlaContactPolicyController.SlaContactPolicyResponse updated =
        controller
            .update(
                new SlaContactPolicyController.SlaContactPolicyRequest(null, List.of(first), "sms"))
            .getBody();
    assertThat(updated).isNotNull();
    assertThat(updated.recipientUserIds()).containsExactly(first);
    assertThat(updated.channel()).isEqualTo("SMS");
  }

  @Test
  void rejectsAForeignTenantId() {
    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        OTHER_TENANT, List.of(), "EMAIL")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(ex.errorCode()).isEqualTo(ErrorCode.FORBIDDEN);
            });
  }

  @Test
  void rejectsANonAdminCaller() {
    TenantContext.set(TENANT, ACTOR, "MEMBER");

    assertThatThrownBy(() -> controller.get())
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        TENANT, List.of(), null)))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  @Test
  void requiresAnAuthenticatedContext() {
    TenantContext.clear();

    assertThatThrownBy(() -> controller.get())
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        TENANT, List.of(), null)))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
  }

  @Test
  void rejectsAnUnknownUserId() {
    UUID unknown = UUID.randomUUID();
    when(users.findByIdAndTenantId(unknown, TENANT)).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        TENANT, List.of(unknown), null)))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(ex.getMessage()).contains("Unknown or deleted user");
            });
  }

  @Test
  void rejectsADeletedUser() {
    UUID deleted = UUID.randomUUID();
    User user = mock(User.class);
    when(user.isDeleted()).thenReturn(true);
    when(users.findByIdAndTenantId(deleted, TENANT)).thenReturn(Optional.of(user));

    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        TENANT, List.of(deleted), null)))
        .isInstanceOfSatisfying(
            AwapException.class, ex -> assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST));
  }

  @Test
  void rejectsAnUnsupportedChannel() {
    assertThatThrownBy(
            () ->
                controller.update(
                    new SlaContactPolicyController.SlaContactPolicyRequest(
                        TENANT, List.of(), "FAX")))
        .isInstanceOfSatisfying(
            AwapException.class,
            ex -> {
              assertThat(ex.status()).isEqualTo(HttpStatus.BAD_REQUEST);
              assertThat(ex.getMessage()).contains("channel is not supported");
            });
  }

  @Test
  void storesAnEmptyPolicyWithoutAChannelWhenAllFieldsAreBlank() {
    UUID contact = UUID.randomUUID();
    User contactUser = activeUser(contact);
    when(users.findByIdAndTenantId(contact, TENANT)).thenReturn(Optional.of(contactUser));
    SlaContactPolicyController.SlaContactPolicyResponse response =
        controller
            .update(
                new SlaContactPolicyController.SlaContactPolicyRequest(
                    TENANT, java.util.Arrays.asList(contact, null, contact), " "))
            .getBody();

    assertThat(response).isNotNull();
    assertThat(response.recipientUserIds()).containsExactly(contact);
    assertThat(response.channel()).isNull();
    verify(repository).upsert(any(SlaContactPolicy.class));
    verify(audit).save(any(OrganizationAuditEvent.class));
    verify(users).findByIdAndTenantId(eq(contact), eq(TENANT));
  }

  @Test
  void allowsASystemAdminToManageAnotherTenantsPolicy() {
    TenantContext.set(TENANT, ACTOR, "SYSTEM_ADMIN");
    UUID contact = UUID.randomUUID();
    User contactUser = activeUser(contact);
    when(users.findByIdAndTenantId(contact, OTHER_TENANT)).thenReturn(Optional.of(contactUser));

    SlaContactPolicyController.SlaContactPolicyResponse response =
        controller
            .update(
                new SlaContactPolicyController.SlaContactPolicyRequest(
                    OTHER_TENANT, List.of(contact), null))
            .getBody();

    assertThat(response).isNotNull();
    assertThat(response.tenantId()).isEqualTo(OTHER_TENANT);
  }

  @Test
  void storesAnEmptyPolicyWhenRecipientListIsNullAndCoversAuditSerializationFallback()
      throws Exception {
    SlaContactPolicyController.SlaContactPolicyResponse response =
        controller
            .update(new SlaContactPolicyController.SlaContactPolicyRequest(TENANT, null, null))
            .getBody();
    assertThat(response).isNotNull();
    assertThat(response.recipientUserIds()).isEmpty();

    com.fasterxml.jackson.databind.ObjectMapper failingMapper =
        mock(com.fasterxml.jackson.databind.ObjectMapper.class);
    org.mockito.Mockito.when(failingMapper.writeValueAsString(any()))
        .thenThrow(new com.fasterxml.jackson.databind.JsonMappingException(null, "boom"));
    SlaContactPolicyService failingService =
        new SlaContactPolicyService(
            repository, users, audit, failingMapper, Clock.fixed(NOW, ZoneOffset.UTC));
    SlaContactPolicyController failingController = new SlaContactPolicyController(failingService);

    SlaContactPolicyController.SlaContactPolicyResponse fallback =
        failingController
            .update(new SlaContactPolicyController.SlaContactPolicyRequest(TENANT, List.of(), null))
            .getBody();
    assertThat(fallback).isNotNull();
  }
}
