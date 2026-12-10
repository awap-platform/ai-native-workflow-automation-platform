package com.awap.identity.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.awap.common.api.AwapException;
import com.awap.common.api.AwapValidationException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.PlanQuotas;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.TenantVerificationToken;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.TenantVerificationTokenRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.TenantSignupRateLimiter;
import com.awap.identity.interfaces.dto.TenantRequest;
import com.awap.identity.interfaces.dto.TenantResponse;
import com.awap.identity.interfaces.dto.TenantSignupResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;

/** Public signup, verification and resend (issue #424). */
@ExtendWith(MockitoExtension.class)
class TenantSignupServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-05T10:00:00Z");
  private static final String IP = "203.0.113.7";

  @Mock private TenantRepository tenantRepository;
  @Mock private UserRepository userRepository;
  @Mock private PasswordEncoder passwordEncoder;
  @Mock private PasswordPolicyService passwordPolicyService;
  @Mock private TenantVerificationTokenRepository verificationRepository;
  @Mock private TenantSignupRateLimiter rateLimiter;
  @Mock private SignupProofOfWork proofOfWork;
  @Mock private ApplicationEventPublisher events;

  private SimpleMeterRegistry meterRegistry;

  private TenantSignupService service(boolean verificationRequired) {
    return new TenantSignupService(
        tenantRepository,
        userRepository,
        passwordEncoder,
        passwordPolicyService,
        verificationRepository,
        rateLimiter,
        proofOfWork,
        events,
        meterRegistry,
        verificationRequired,
        Clock.fixed(NOW, ZoneOffset.UTC));
  }

  private static TenantRequest request() {
    return new TenantRequest(
        "Acme-Corp", "Acme Corp", "Admin@Acme.com ", "Str0ng-Passw0rd!", "Admin User");
  }

  @BeforeEach
  void setUp() {
    meterRegistry = new SimpleMeterRegistry();
  }

  private double count(String outcome, String reason) {
    return meterRegistry
        .find(TenantSignupService.SIGNUP_METRIC)
        .tag("outcome", outcome)
        .tag("reason", reason)
        .counter()
        .count();
  }

  @Test
  void signupCreatesAPendingTenantWithFreeQuotasAndAToken() {
    when(proofOfWork.verify("admin@acme.com", "proof")).thenReturn(true);
    when(passwordEncoder.encode(anyString())).thenReturn("encoded");

    TenantSignupResponse response = service(true).request(request(), IP, "proof");

    ArgumentCaptor<Tenant> tenant = ArgumentCaptor.forClass(Tenant.class);
    verify(tenantRepository).save(tenant.capture());
    assertThat(tenant.getValue().getSlug()).isEqualTo("acme-corp");
    assertThat(tenant.getValue().isPendingVerification()).isTrue();
    assertThat(tenant.getValue().getPlan()).isEqualTo(PlanQuotas.FREE);
    assertThat(response.status()).isEqualTo("PENDING_VERIFICATION");
    assertThat(response.maxUsers()).isEqualTo(100);
    assertThat(response.maxWorkflows()).isEqualTo(50);
    assertThat(response.maxAiCallsPerMonth()).isEqualTo(1_000);
    assertThat(response.verificationExpiresAt()).isEqualTo(NOW.plusSeconds(86_400));
    verify(verificationRepository).save(any(TenantVerificationToken.class));
    verify(verificationRepository).recordSignupAudit(any(), eq("TENANT_SIGNUP_REQUESTED"), any());
    assertThat(count("requested", "none")).isEqualTo(1.0);
    // The password policy is enforced on the canonical slug and normalised e-mail.
    verify(passwordPolicyService)
        .enforce(
            "adminPassword",
            "Str0ng-Passw0rd!",
            null,
            null,
            "acme-corp",
            "admin@acme.com",
            "Admin User");
  }

  @Test
  void signupWithoutVerificationCreatesAnActiveTenantAndNoToken() {
    when(proofOfWork.verify(any(), any())).thenReturn(true);
    when(passwordEncoder.encode(anyString())).thenReturn("encoded");

    TenantSignupResponse response = service(false).request(request(), IP, null);

    assertThat(response.status()).isEqualTo("ACTIVE");
    assertThat(response.verificationExpiresAt()).isNull();
    verify(verificationRepository, never()).save(any(TenantVerificationToken.class));
  }

  @Test
  void aReservedSlugIsRejectedBeforeAnyBudgetOrDatabaseWork() {
    assertThatThrownBy(() -> service(true).request(reservedRequest(), IP, "proof"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_SLUG_RESERVED));

    assertThat(count("rejected", "reserved")).isEqualTo(1.0);
    verifyNoInteractions(rateLimiter, tenantRepository);
    // The rejection is still written to the immutable trail, as a platform-level event.
    verify(verificationRepository)
        .recordSignupAudit(null, "TENANT_SIGNUP_REJECTED", "reason=RESERVED");
  }

  @Test
  void aMalformedSlugIsRejectedAsInvalid() {
    TenantRequest request =
        new TenantRequest("acme_corp", "Acme", "admin@acme.com", "Str0ng-Passw0rd!", "Admin");

    assertThatThrownBy(() -> service(true).request(request, IP, "proof"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_SLUG_INVALID));
    assertThat(count("rejected", "invalid_format")).isEqualTo(1.0);
  }

  @Test
  void aDisposableDomainIsRejected() {
    TenantRequest request =
        new TenantRequest("acme", "Acme", "user@mailinator.com", "Str0ng-Passw0rd!", "Admin");

    assertThatThrownBy(() -> service(true).request(request, IP, "proof"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode()).isEqualTo(ErrorCode.VALIDATION_FAILED));
    assertThat(count("rejected", "disposable_email")).isEqualTo(1.0);
    verifyNoInteractions(rateLimiter);
  }

  @Test
  void aDuplicateSlugAnswersWithAGenericConflict() {
    when(proofOfWork.verify(any(), any())).thenReturn(true);
    when(tenantRepository.existsBySlug("acme-corp")).thenReturn(true);

    assertThatThrownBy(() -> service(true).request(request(), IP, "proof"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e -> {
              AwapException conflict = (AwapException) e;
              assertThat(conflict.errorCode()).isEqualTo(ErrorCode.TENANT_ALREADY_EXISTS);
              assertThat(conflict.status().value()).isEqualTo(409);
              assertThat(conflict.getMessage()).doesNotContain("acme-corp");
            });
    assertThat(count("rejected", "duplicate_slug")).isEqualTo(1.0);
    verify(tenantRepository, never()).save(any(Tenant.class));
  }

  @Test
  void aMissingProofOfWorkIsRejected() {
    when(proofOfWork.verify(any(), any())).thenReturn(false);

    assertThatThrownBy(() -> service(true).request(request(), IP, null))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_SIGNUP_PROOF_REQUIRED));
    assertThat(count("rejected", "missing_proof")).isEqualTo(1.0);
  }

  @Test
  void aWeakPasswordStopsBeforeHashingOrWriting() {
    when(proofOfWork.verify(any(), any())).thenReturn(true);
    doThrow(new AwapValidationException("weak", java.util.List.of()))
        .when(passwordPolicyService)
        .enforce(anyString(), anyString(), any(), any(), anyString(), anyString(), anyString());

    assertThatThrownBy(() -> service(true).request(request(), IP, "proof"))
        .isInstanceOf(AwapValidationException.class);
    verify(passwordEncoder, never()).encode(anyString());
    verify(tenantRepository, never()).save(any(Tenant.class));
  }

  @Test
  void verificationActivatesTheTenant() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    Tenant active = activeTenant();
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(eq(token.getId()), any())).thenReturn(true);
    when(verificationRepository.activateTenant(eq(token.getTenantId()), any())).thenReturn(true);
    when(tenantRepository.findByIdRls(token.getTenantId())).thenReturn(Optional.of(active));

    TenantResponse response = service(true).verify("raw-token");

    assertThat(response.active()).isTrue();
    verify(verificationRepository)
        .recordSignupAudit(eq(active.getId()), eq("TENANT_SIGNUP_VERIFIED"), any());
    assertThat(count("verified", "none")).isEqualTo(1.0);
  }

  @Test
  void verificationWithoutATokenIsNotFound() {
    assertThatThrownBy(() -> service(true).verify("  "))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(404));
    assertThatThrownBy(() -> service(true).verify(null)).isInstanceOf(AwapException.class);
  }

  @Test
  void anUnknownTokenIsNotFound() {
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service(true).verify("unknown"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_VERIFICATION_INVALID));
  }

  @Test
  void anAlreadyUsedTokenConflicts() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    token.markUsed(NOW.minusSeconds(5));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));

    assertThatThrownBy(() -> service(true).verify("used"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_VERIFICATION_USED));
    verify(verificationRepository, never()).consume(any(), any());
  }

  @Test
  void anExpiredTokenIsGone() {
    TenantVerificationToken token = token(NOW.minusSeconds(1));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));

    assertThatThrownBy(() -> service(true).verify("expired"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e -> {
              assertThat(((AwapException) e).errorCode())
                  .isEqualTo(ErrorCode.TENANT_VERIFICATION_EXPIRED);
              assertThat(((AwapException) e).status().value()).isEqualTo(410);
            });
  }

  @Test
  void losingTheConsumptionRaceConflicts() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(any(), any())).thenReturn(false);

    assertThatThrownBy(() -> service(true).verify("raced"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_VERIFICATION_USED));
  }

  @Test
  void aPendingTenantThatCouldNotBeActivatedConflicts() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    Tenant pending = Tenant.pendingSignup("acme-corp", "Acme", PlanQuotas.forPlan("FREE"));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(any(), any())).thenReturn(true);
    when(verificationRepository.activateTenant(any(), any())).thenReturn(false);
    when(tenantRepository.findByIdRls(token.getTenantId())).thenReturn(Optional.of(pending));

    assertThatThrownBy(() -> service(true).verify("stuck"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(409));
  }

  @Test
  void activationIsIdempotentForAnAlreadyActiveTenant() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    Tenant active = activeTenant();
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(any(), any())).thenReturn(true);
    when(verificationRepository.activateTenant(any(), any())).thenReturn(false);
    when(tenantRepository.findByIdRls(token.getTenantId())).thenReturn(Optional.of(active));

    assertThat(service(true).verify("already-active").active()).isTrue();
  }

  @Test
  void verificationForAVanishedTenantIsNotFound() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(any(), any())).thenReturn(true);
    when(verificationRepository.activateTenant(any(), any())).thenReturn(false);
    when(tenantRepository.findByIdRls(token.getTenantId())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service(true).verify("orphan"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e ->
                assertThat(((AwapException) e).errorCode())
                    .isEqualTo(ErrorCode.TENANT_VERIFICATION_INVALID));
  }

  @Test
  void resendIssuesAFreshTokenForAPendingTenant() {
    Tenant pending = Tenant.pendingSignup("acme-corp", "Acme", PlanQuotas.forPlan("FREE"));
    when(tenantRepository.findBySlugRls("acme-corp")).thenReturn(Optional.of(pending));
    when(userRepository.findByTenantIdAndEmailRls(pending.getId(), "admin@acme.com"))
        .thenReturn(
            Optional.of(
                new com.awap.identity.domain.User(
                    pending.getId(),
                    "admin@acme.com",
                    "hash",
                    "Admin",
                    com.awap.identity.domain.Role.TENANT_ADMIN)));

    TenantSignupResponse response = service(true).resend("Acme-Corp", " Admin@Acme.com ");

    assertThat(response.status()).isEqualTo("PENDING_VERIFICATION");
    assertThat(response.verificationExpiresAt()).isEqualTo(NOW.plusSeconds(86_400));
    verify(verificationRepository).save(any(TenantVerificationToken.class));
    verify(rateLimiter).checkResend("admin@acme.com");
    assertThat(count("resent", "none")).isEqualTo(1.0);
  }

  @Test
  void resendForAnActiveTenantIsANoOp() {
    when(tenantRepository.findBySlugRls("acme-corp")).thenReturn(Optional.of(activeTenant()));

    TenantSignupResponse response = service(true).resend("acme-corp", "admin@acme.com");

    assertThat(response.status()).isEqualTo("ACTIVE");
    assertThat(response.verificationExpiresAt()).isNull();
    verify(verificationRepository, never()).save(any(TenantVerificationToken.class));
  }

  @Test
  void resendForAnUnknownTenantOrUserIsNotFound() {
    when(tenantRepository.findBySlugRls("acme-corp")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service(true).resend("acme-corp", "admin@acme.com"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(404));

    Tenant pending = Tenant.pendingSignup("acme-corp", "Acme", PlanQuotas.forPlan("FREE"));
    when(tenantRepository.findBySlugRls("acme-corp")).thenReturn(Optional.of(pending));
    when(userRepository.findByTenantIdAndEmailRls(any(), anyString())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service(true).resend("acme-corp", "stranger@acme.com"))
        .isInstanceOf(AwapException.class)
        .satisfies(e -> assertThat(((AwapException) e).status().value()).isEqualTo(404));
  }

  @Test
  void anUnknownHashAlgorithmFailsLoudly() {
    assertThatThrownBy(() -> TenantSignupService.digest("NOPE-512", new byte[] {1}))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("NOPE-512");
  }

  @Test
  void signupHandsTheRawTokenToTheNotifierOnce() {
    when(proofOfWork.verify(any(), any())).thenReturn(true);
    when(passwordEncoder.encode(anyString())).thenReturn("encoded");

    service(true).request(request(), IP, "proof");

    ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
    verify(events).publishEvent(published.capture());
    TenantSignupVerificationRequested request =
        (TenantSignupVerificationRequested) published.getValue();
    // 32 random bytes, base64url, no padding: the e-mail carries the only copy of the value.
    assertThat(request.rawToken()).matches("^[A-Za-z0-9_-]{43}$");
    assertThat(request.adminEmail()).isEqualTo("admin@acme.com");
    assertThat(request.expiresAt()).isEqualTo(NOW.plusSeconds(86_400));
    assertThat(request.tenantSlug()).isEqualTo("acme-corp");
    // The event must not leak the token when somebody logs it.
    assertThat(request.toString()).doesNotContain(request.rawToken());
  }

  @Test
  void aDeliveryFailureKeepsTheSignupAndCountsTheOutcome() {
    when(proofOfWork.verify(any(), any())).thenReturn(true);
    when(passwordEncoder.encode(anyString())).thenReturn("encoded");
    doThrow(new IllegalStateException("smtp down")).when(events).publishEvent(any(Object.class));

    TenantSignupResponse response = service(true).request(request(), IP, "proof");

    assertThat(response.status()).isEqualTo("PENDING_VERIFICATION");
    assertThat(count("delivery_failed", "channel")).isEqualTo(1.0);
    assertThat(count("requested", "none")).isEqualTo(1.0);
    verify(tenantRepository).save(any(Tenant.class));
  }

  @Test
  void aTenantThatVanishesAfterActivationIsNotFound() {
    TenantVerificationToken token = token(NOW.plusSeconds(3600));
    when(verificationRepository.findByTokenHashRls(anyString())).thenReturn(Optional.of(token));
    when(verificationRepository.consume(any(), any())).thenReturn(true);
    when(verificationRepository.activateTenant(any(), any())).thenReturn(true);
    when(tenantRepository.findByIdRls(token.getTenantId())).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service(true).verify("gone"))
        .isInstanceOf(AwapException.class)
        .satisfies(
            e -> assertThat(((AwapException) e).errorCode()).isEqualTo(ErrorCode.TENANT_NOT_FOUND));
  }

  private static TenantRequest reservedRequest() {
    return new TenantRequest("admin", "Admin", "admin@acme.com", "Str0ng-Passw0rd!", "Admin");
  }

  private static TenantVerificationToken token(Instant expiresAt) {
    return new TenantVerificationToken(UUID.randomUUID(), "hash", "admin@acme.com", expiresAt);
  }

  private static Tenant activeTenant() {
    return new Tenant("acme-corp", "Acme", "FREE", 10, 5, 100);
  }
}
