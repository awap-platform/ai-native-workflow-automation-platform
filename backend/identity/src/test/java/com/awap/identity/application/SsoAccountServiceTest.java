package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoIdentity;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.SsoIdentityRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SsoAccountServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID PROVIDER = UUID.randomUUID();
  private static final TokenPair PAIR = new TokenPair("access", "refresh", 900L);

  private final TenantRepository tenantRepository = mock(TenantRepository.class);
  private final UserRepository userRepository = mock(UserRepository.class);
  private final SsoIdentityRepository identityRepository = mock(SsoIdentityRepository.class);
  private final AuthService authService = mock(AuthService.class);
  private final SsoAccountService service =
      new SsoAccountService(tenantRepository, userRepository, identityRepository, authService);

  private Tenant activeTenant() {
    Tenant tenant = new Tenant("acme", "Acme", "FREE", 10, 5, 100);
    when(tenantRepository.findByIdRls(tenant.getId())).thenReturn(Optional.of(tenant));
    return tenant;
  }

  private void issueSession(User user) {
    when(authService.issueSsoSession(user)).thenReturn(PAIR);
  }

  @Test
  void rejectsIncompleteIdentityData() {
    UUID tenant = UUID.randomUUID();
    assertThatThrownBy(() -> service.signIn(tenant, PROVIDER, null, "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> service.signIn(tenant, PROVIDER, " ", "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> service.signIn(tenant, PROVIDER, "sub", null, "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(
            () -> service.signIn(tenant, PROVIDER, "sub", "not-an-email", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsUnknownPendingOrInactiveTenants() {
    UUID unknown = UUID.randomUUID();
    when(tenantRepository.findByIdRls(unknown)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.signIn(unknown, PROVIDER, "sub", "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("tenant was not found");

    Tenant pending =
        Tenant.pendingSignup(
            "pending", "Pending", new com.awap.identity.domain.PlanQuotas(1, 1, 1));
    when(tenantRepository.findByIdRls(pending.getId())).thenReturn(Optional.of(pending));
    assertThatThrownBy(
            () -> service.signIn(pending.getId(), PROVIDER, "sub", "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("Verify");

    Tenant inactive = mock(Tenant.class);
    when(inactive.isPendingVerification()).thenReturn(false);
    when(inactive.isActive()).thenReturn(false);
    when(tenantRepository.findByIdRls(inactive.getId())).thenReturn(Optional.of(inactive));
    assertThatThrownBy(
            () -> service.signIn(inactive.getId(), PROVIDER, "sub", "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not active");
  }

  @Test
  void firstSignInProvisionsTheUserLinksTheIdentityAndIssuesASession() {
    Tenant tenant = activeTenant();
    User saved = new User(tenant.getId(), "ada@acme.test", "hash", "Ada", Role.MANAGER);
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-1"))
        .thenReturn(Optional.empty());
    when(userRepository.findFirstByTenantIdAndEmailIgnoreCase(tenant.getId(), "ada@acme.test"))
        .thenReturn(Optional.empty());
    when(userRepository.save(any(User.class))).thenReturn(saved);
    when(identityRepository.existsByProviderIdAndUserId(PROVIDER, saved.getId())).thenReturn(false);
    issueSession(saved);

    TokenPair result =
        service.signIn(
            tenant.getId(), PROVIDER, "sub-1", " Ada@Acme.Test ", "  Ada Lovelace ", Role.MANAGER);

    assertThat(result).isSameAs(PAIR);
    verify(userRepository).save(any(User.class));
    verify(identityRepository).save(any(SsoIdentity.class));
    verify(authService).issueSsoSession(saved);
  }

  @Test
  void firstSignInWithExistingEmailLinksAndDoesNotDuplicateTheUser() {
    Tenant tenant = activeTenant();
    User existing = new User(tenant.getId(), "ada@acme.test", "hash", "Ada", Role.EMPLOYEE);
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-2"))
        .thenReturn(Optional.empty());
    when(userRepository.findFirstByTenantIdAndEmailIgnoreCase(tenant.getId(), "ada@acme.test"))
        .thenReturn(Optional.of(existing));
    when(identityRepository.existsByProviderIdAndUserId(PROVIDER, existing.getId()))
        .thenReturn(false);
    issueSession(existing);

    service.signIn(tenant.getId(), PROVIDER, "sub-2", "ada@acme.test", " ", Role.EMPLOYEE);

    verify(userRepository, never()).save(any(User.class));
    verify(identityRepository).save(any(SsoIdentity.class));
  }

  @Test
  void linkedIdentitySkipsCreatingASecondLinkAndAppliesTheMappedRole() {
    Tenant tenant = activeTenant();
    User user = new User(tenant.getId(), "ada@acme.test", "hash", "Ada", Role.EMPLOYEE);
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-3"))
        .thenReturn(
            Optional.of(
                new SsoIdentity(tenant.getId(), PROVIDER, user.getId(), "sub-3", Instant.now())));
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(identityRepository.existsByProviderIdAndUserId(PROVIDER, user.getId())).thenReturn(true);
    issueSession(user);

    service.signIn(tenant.getId(), PROVIDER, "sub-3", "ada@acme.test", null, Role.MANAGER);

    assertThat(user.getRole()).isEqualTo(Role.MANAGER);
    verify(userRepository).save(user);
    verify(identityRepository, never()).save(any());
  }

  @Test
  void aLinkedIdentityWhoseUserIsMissingOrDeletedIsRejected() {
    Tenant tenant = activeTenant();
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-4"))
        .thenReturn(
            Optional.of(
                new SsoIdentity(
                    tenant.getId(), PROVIDER, UUID.randomUUID(), "sub-4", Instant.now())));
    when(userRepository.findById(any())).thenReturn(Optional.empty());
    assertThatThrownBy(
            () -> service.signIn(tenant.getId(), PROVIDER, "sub-4", "a@b.c", "A", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class);

    User deleted = new User(tenant.getId(), "gone@acme.test", "hash", "Gone", Role.EMPLOYEE);
    deleted.markDeleted();
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-5"))
        .thenReturn(
            Optional.of(
                new SsoIdentity(
                    tenant.getId(), PROVIDER, deleted.getId(), "sub-5", Instant.now())));
    when(userRepository.findById(deleted.getId())).thenReturn(Optional.of(deleted));
    assertThatThrownBy(
            () ->
                service.signIn(
                    tenant.getId(), PROVIDER, "sub-5", "gone@acme.test", "Gone", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not available");
  }

  @Test
  void aUserFromAnotherTenantIsRejected() {
    Tenant tenant = activeTenant();
    User foreign = new User(UUID.randomUUID(), "x@acme.test", "hash", "X", Role.EMPLOYEE);
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-6"))
        .thenReturn(
            Optional.of(
                new SsoIdentity(
                    tenant.getId(), PROVIDER, foreign.getId(), "sub-6", Instant.now())));
    when(userRepository.findById(foreign.getId())).thenReturn(Optional.of(foreign));

    assertThatThrownBy(
            () ->
                service.signIn(
                    tenant.getId(), PROVIDER, "sub-6", "x@acme.test", "X", Role.EMPLOYEE))
        .isInstanceOf(AwapException.class)
        .hasMessageContaining("not available");
  }

  @Test
  void nullMappedRoleDefaultsToEmployeeAndUnchangedRoleIsNotSaved() {
    Tenant tenant = activeTenant();
    User user = new User(tenant.getId(), "ada@acme.test", "hash", "Ada", Role.EMPLOYEE);
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-7"))
        .thenReturn(
            Optional.of(
                new SsoIdentity(tenant.getId(), PROVIDER, user.getId(), "sub-7", Instant.now())));
    when(userRepository.findById(user.getId())).thenReturn(Optional.of(user));
    when(identityRepository.existsByProviderIdAndUserId(PROVIDER, user.getId())).thenReturn(true);
    issueSession(user);

    service.signIn(tenant.getId(), PROVIDER, "sub-7", "ada@acme.test", "Ada", null);

    assertThat(user.getRole()).isEqualTo(Role.EMPLOYEE);
    verify(userRepository, never()).save(any());
  }

  @Test
  void existingIdentityForTheSameProviderAndUserDoesNotCreateAnotherLink() {
    Tenant tenant = activeTenant();
    when(identityRepository.findByProviderIdAndExternalSubject(PROVIDER, "sub-8"))
        .thenReturn(Optional.empty());
    User saved = new User(tenant.getId(), "new@acme.test", "hash", "new@acme.test", Role.EMPLOYEE);
    when(userRepository.findFirstByTenantIdAndEmailIgnoreCase(tenant.getId(), "new@acme.test"))
        .thenReturn(Optional.empty());
    when(userRepository.save(any(User.class))).thenReturn(saved);
    when(identityRepository.existsByProviderIdAndUserId(PROVIDER, saved.getId())).thenReturn(true);
    issueSession(saved);

    service.signIn(tenant.getId(), PROVIDER, "sub-8", "new@acme.test", null, Role.EMPLOYEE);

    verify(identityRepository, never()).save(any());
    verify(userRepository).save(any(User.class));
  }
}
