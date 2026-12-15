package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.SsoIdentity;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.SsoIdentityRepository;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.UserRepository;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Just-in-Time provisioning and local session issuance for federated identities.
 *
 * <p>An IdP-authenticated subject is linked to a local user by (provider, subject). The first
 * sign-in creates the user and the link in one transaction — there is no self-service signup step —
 * and every later sign-in applies the mapped role from the IdP claims. The local password hash is
 * an unusable sentinel, so a federated account cannot fall back to password login.
 */
@Service
public class SsoAccountService {

  /**
   * Sentinel value that no password hash can match; password login stays disabled for SSO accounts.
   */
  static final String FEDERATED_LOGIN_SENTINEL = "!sso-only";

  private final TenantRepository tenantRepository;
  private final UserRepository userRepository;
  private final SsoIdentityRepository identityRepository;
  private final AuthService authService;

  public SsoAccountService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      SsoIdentityRepository identityRepository,
      AuthService authService) {
    this.tenantRepository = tenantRepository;
    this.userRepository = userRepository;
    this.identityRepository = identityRepository;
    this.authService = authService;
  }

  @Transactional
  public TokenPair signIn(
      UUID tenantId,
      UUID providerId,
      String externalSubject,
      String email,
      String fullName,
      Role mappedRole) {
    if (externalSubject == null
        || externalSubject.isBlank()
        || email == null
        || email.isBlank()
        || !email.contains("@")) {
      throw new AwapException(
          ErrorCode.SSO_TOKEN_INVALID,
          HttpStatus.UNAUTHORIZED,
          "The identity provider did not return a usable subject and e-mail address.");
    }
    Tenant tenant =
        tenantRepository
            .findByIdRls(tenantId)
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_NOT_FOUND,
                        HttpStatus.NOT_FOUND,
                        "The tenant was not found."));
    if (tenant.isPendingVerification()) {
      throw new AwapException(
          ErrorCode.TENANT_NOT_VERIFIED,
          HttpStatus.FORBIDDEN,
          "Verify the admin e-mail address before signing in.");
    }
    if (!tenant.isActive() || tenant.isDeleted()) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "The tenant is not active.");
    }
    String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
    String displayName = fullName == null || fullName.isBlank() ? normalizedEmail : fullName.trim();
    Role role = mappedRole == null ? Role.EMPLOYEE : mappedRole;

    User user =
        resolveUser(tenantId, providerId, externalSubject, normalizedEmail, displayName, role);
    if (user.isDeleted() || !user.getTenantId().equals(tenantId)) {
      throw new AwapException(
          ErrorCode.UNAUTHORIZED, HttpStatus.UNAUTHORIZED, "The linked account is not available.");
    }
    if (user.getRole() != role) {
      user.assignRole(role);
      userRepository.save(user);
    }
    return authService.issueSsoSession(user);
  }

  private User resolveUser(
      UUID tenantId,
      UUID providerId,
      String externalSubject,
      String email,
      String displayName,
      Role role) {
    Optional<SsoIdentity> existingLink =
        identityRepository.findByProviderIdAndExternalSubject(providerId, externalSubject);
    if (existingLink.isPresent()) {
      return userRepository
          .findById(existingLink.get().getUserId())
          .orElseThrow(
              () ->
                  new AwapException(
                      ErrorCode.UNAUTHORIZED,
                      HttpStatus.UNAUTHORIZED,
                      "The linked account is not available."));
    }
    Optional<User> existingUser =
        userRepository.findFirstByTenantIdAndEmailIgnoreCase(tenantId, email);
    User user;
    if (existingUser.isPresent()) {
      user = existingUser.get();
    } else {
      user =
          userRepository.save(
              new User(tenantId, email, FEDERATED_LOGIN_SENTINEL, displayName, role));
    }
    if (!identityRepository.existsByProviderIdAndUserId(providerId, user.getId())) {
      identityRepository.save(
          new SsoIdentity(tenantId, providerId, user.getId(), externalSubject, Instant.now()));
    }
    return user;
  }
}
