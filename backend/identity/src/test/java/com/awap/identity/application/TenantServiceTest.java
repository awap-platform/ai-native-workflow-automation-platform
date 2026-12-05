package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.AwapValidationException;
import com.awap.identity.domain.Invitation;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.InvitationRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.interfaces.dto.AcceptInvitationRequest;
import com.awap.identity.interfaces.dto.InviteUserRequest;
import com.awap.identity.interfaces.dto.LimitsRequest;
import com.awap.identity.interfaces.dto.TenantResponse;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

@ExtendWith(MockitoExtension.class)
class TenantServiceTest {

  @Mock private TenantRepository tenantRepository;
  @Mock private UserRepository userRepository;
  @Mock private PasswordEncoder passwordEncoder;
  @Mock private InvitationRepository invitationRepository;
  @Mock private PasswordPolicyService passwordPolicyService;

  private TenantService tenantService;

  @BeforeEach
  void setUp() {
    tenantService =
        new TenantService(
            tenantRepository,
            userRepository,
            passwordEncoder,
            invitationRepository,
            passwordPolicyService);
  }

  @Test
  void updateLimitsRejectsNonAdminCrossTenantAccess() {
    UUID targetTenantId = UUID.randomUUID();
    UUID callerTenantId = UUID.randomUUID();

    assertThatThrownBy(
            () ->
                tenantService.updateLimits(
                    targetTenantId,
                    new LimitsRequest("PRO", 20, 20, 2000),
                    callerTenantId,
                    "TENANT_ADMIN"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void updateLimitsAsSystemAdminReReadsAfterRlsUpdate() {
    UUID targetTenantId = UUID.randomUUID();
    UUID callerTenantId = UUID.randomUUID();
    Tenant updated = new Tenant("acme", "Acme", "PRO", 20, 20, 2000);
    when(tenantRepository.findByIdRls(targetTenantId)).thenReturn(Optional.of(updated));

    TenantResponse response =
        tenantService.updateLimits(
            targetTenantId, new LimitsRequest("PRO", 20, 20, 2000), callerTenantId, "SYSTEM_ADMIN");

    assertThat(response.plan()).isEqualTo("PRO");
    assertThat(response.maxUsers()).isEqualTo(20);
    verify(tenantRepository).updateLimitsRls(targetTenantId, "PRO", 20, 20, 2000);
  }

  @Test
  void inviteUserRejectsUnknownRole() {
    UUID tenantId = UUID.randomUUID();
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 10, 1000);
    when(tenantRepository.findById(tenantId)).thenReturn(Optional.of(tenant));

    assertThatThrownBy(
            () ->
                tenantService.inviteUser(
                    tenantId,
                    new InviteUserRequest("user@acme.com", "SUPER_USER"),
                    tenantId,
                    "TENANT_ADMIN",
                    UUID.randomUUID()))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void acceptInvitationAssignsInvitedRoleToExistingUser() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 10, 1000);
    Invitation invitation =
        new Invitation(
            tenant.getId(),
            "user@acme.com",
            Role.MANAGER,
            "hash",
            Instant.now().plusSeconds(3600),
            null);
    User existing = new User(tenant.getId(), "user@acme.com", "encoded", "User", Role.EMPLOYEE);

    when(invitationRepository.findByTokenHash(anyString())).thenReturn(Optional.of(invitation));
    when(tenantRepository.findByIdRls(tenant.getId())).thenReturn(Optional.of(tenant));
    when(userRepository.countByTenantIdAndDeletedFalseRls(tenant.getId())).thenReturn(1L);
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "user@acme.com"))
        .thenReturn(Optional.of(existing));

    tenantService.acceptInvitation("raw-token", new AcceptInvitationRequest(null, null));

    assertThat(existing.getRole()).isEqualTo(Role.MANAGER);
    verify(userRepository).save(existing);
  }

  @Test
  void acceptInvitationCreatesANewUserAfterThePolicyAcceptsThePassword() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 10, 1000);
    Invitation invitation =
        new Invitation(
            tenant.getId(),
            "new@acme.com",
            Role.EMPLOYEE,
            "hash",
            Instant.now().plusSeconds(3600),
            null);
    when(invitationRepository.findByTokenHash(anyString())).thenReturn(Optional.of(invitation));
    when(tenantRepository.findByIdRls(tenant.getId())).thenReturn(Optional.of(tenant));
    when(userRepository.countByTenantIdAndDeletedFalseRls(tenant.getId())).thenReturn(0L);
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "new@acme.com"))
        .thenReturn(Optional.empty());
    when(passwordEncoder.encode("Str0ng-Passw0rd!")).thenReturn("{argon2}hash");

    tenantService.acceptInvitation(
        "raw-token", new AcceptInvitationRequest("New User", "Str0ng-Passw0rd!"));

    verify(passwordPolicyService)
        .enforce(
            "password",
            "Str0ng-Passw0rd!",
            tenant.getId(),
            null,
            "acme",
            "new@acme.com",
            "New User");
    verify(userRepository).save(any(User.class));
    verify(passwordPolicyService).remember(eq(tenant.getId()), any(UUID.class), eq("{argon2}hash"));
  }

  @Test
  void acceptInvitationStopsBeforeHashingWhenThePolicyRejectsThePassword() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 10, 1000);
    Invitation invitation =
        new Invitation(
            tenant.getId(),
            "new@acme.com",
            Role.EMPLOYEE,
            "hash",
            Instant.now().plusSeconds(3600),
            null);
    when(invitationRepository.findByTokenHash(anyString())).thenReturn(Optional.of(invitation));
    when(tenantRepository.findByIdRls(tenant.getId())).thenReturn(Optional.of(tenant));
    when(userRepository.countByTenantIdAndDeletedFalseRls(tenant.getId())).thenReturn(0L);
    when(userRepository.findByTenantIdAndEmailRls(tenant.getId(), "new@acme.com"))
        .thenReturn(Optional.empty());
    doThrow(new AwapValidationException("weak", java.util.List.of()))
        .when(passwordPolicyService)
        .enforce("password", "123456", tenant.getId(), null, "acme", "new@acme.com", null);

    assertThatThrownBy(
            () ->
                tenantService.acceptInvitation(
                    "raw-token", new AcceptInvitationRequest(null, "123456")))
        .isInstanceOf(AwapValidationException.class);
    verify(passwordEncoder, never()).encode(anyString());
  }
}
