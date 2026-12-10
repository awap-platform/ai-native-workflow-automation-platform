package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.domain.DisposableEmailDomains;
import com.awap.identity.domain.PlanQuotas;
import com.awap.identity.domain.Role;
import com.awap.identity.domain.Tenant;
import com.awap.identity.domain.TenantSlug;
import com.awap.identity.domain.TenantVerificationToken;
import com.awap.identity.domain.User;
import com.awap.identity.infrastructure.TenantRepository;
import com.awap.identity.infrastructure.TenantVerificationTokenRepository;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.identity.infrastructure.security.TenantSignupRateLimiter;
import com.awap.identity.interfaces.dto.TenantRequest;
import com.awap.identity.interfaces.dto.TenantResponse;
import com.awap.identity.interfaces.dto.TenantSignupResponse;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Public, unauthenticated tenant signup (issue #424).
 *
 * <p>The endpoint that used to create a login-ready tenant and admin account in a single call is
 * now split in two: {@link #request} creates a tenant in {@code PENDING_VERIFICATION} behind an IP
 * and e-mail budget, an optional proof-of-work challenge and the slug rules, and {@link #verify}
 * activates it with a single-use, hashed, 24-hour token. Login refuses a pending tenant, so a
 * fabricated admin account is worthless without control of the mailbox.
 */
@Service
public class TenantSignupService {

  /** Metric published per signup attempt; alert on a rejection spike (abuse) and on silence. */
  public static final String SIGNUP_METRIC = "awap_tenant_signup_total";

  public static final String AUDIT_REQUESTED = "TENANT_SIGNUP_REQUESTED";
  public static final String AUDIT_VERIFIED = "TENANT_SIGNUP_VERIFIED";
  public static final String AUDIT_REJECTED = "TENANT_SIGNUP_REJECTED";

  private static final Logger LOGGER = LoggerFactory.getLogger(TenantSignupService.class);
  private static final Duration TOKEN_TTL = Duration.ofHours(24);

  private final TenantRepository tenantRepository;
  private final UserRepository userRepository;
  private final PasswordEncoder passwordEncoder;
  private final PasswordPolicyService passwordPolicyService;
  private final TenantVerificationTokenRepository verificationRepository;
  private final TenantSignupRateLimiter rateLimiter;
  private final SignupProofOfWork proofOfWork;
  private final ApplicationEventPublisher events;
  private final MeterRegistry meterRegistry;
  private final boolean verificationRequired;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();

  @Autowired
  public TenantSignupService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      PasswordEncoder passwordEncoder,
      PasswordPolicyService passwordPolicyService,
      TenantVerificationTokenRepository verificationRepository,
      TenantSignupRateLimiter rateLimiter,
      SignupProofOfWork proofOfWork,
      ApplicationEventPublisher events,
      MeterRegistry meterRegistry,
      @Value("${awap.tenant-signup.verification-required:true}") boolean verificationRequired) {
    this(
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
        Clock.systemUTC());
  }

  TenantSignupService(
      TenantRepository tenantRepository,
      UserRepository userRepository,
      PasswordEncoder passwordEncoder,
      PasswordPolicyService passwordPolicyService,
      TenantVerificationTokenRepository verificationRepository,
      TenantSignupRateLimiter rateLimiter,
      SignupProofOfWork proofOfWork,
      ApplicationEventPublisher events,
      MeterRegistry meterRegistry,
      boolean verificationRequired,
      Clock clock) {
    this.tenantRepository = tenantRepository;
    this.userRepository = userRepository;
    this.passwordEncoder = passwordEncoder;
    this.passwordPolicyService = passwordPolicyService;
    this.verificationRepository = verificationRepository;
    this.rateLimiter = rateLimiter;
    this.proofOfWork = proofOfWork;
    this.events = events;
    this.meterRegistry = meterRegistry;
    this.verificationRequired = verificationRequired;
    this.clock = clock;
  }

  /** Handles {@code POST /api/v1/tenants}. */
  @Transactional
  public TenantSignupResponse request(TenantRequest request, String clientIp, String proof) {
    String email = normaliseEmail(request.adminEmail());
    String slug = normaliseSlug(request.slug());
    if (DisposableEmailDomains.isDisposable(email)) {
      recordRejection("disposable_email", slug);
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "Disposable e-mail domains are not accepted.");
    }
    rateLimiter.checkIp(clientIp == null ? "unknown" : clientIp);
    rateLimiter.checkEmail(email);
    if (!proofOfWork.verify(email, proof)) {
      recordRejection("missing_proof", slug);
      throw new AwapException(
          ErrorCode.TENANT_SIGNUP_PROOF_REQUIRED,
          HttpStatus.BAD_REQUEST,
          "The signup proof-of-work is missing or invalid.");
    }
    if (tenantRepository.existsBySlug(slug)) {
      // Generic wording: the response must not confirm whether the tenant exists (T25-N11).
      recordRejection("duplicate_slug", slug);
      throw new AwapException(
          ErrorCode.TENANT_ALREADY_EXISTS,
          HttpStatus.CONFLICT,
          "The signup could not be completed with these details.");
    }
    // Issue #422: the policy runs before anything is hashed or persisted.
    passwordPolicyService.enforce(
        "adminPassword", request.adminPassword(), null, null, slug, email, request.adminFullName());

    PlanQuotas quotas = PlanQuotas.forPlan(PlanQuotas.publicSignupPlan());
    Tenant tenant =
        verificationRequired
            ? Tenant.pendingSignup(slug, request.name(), quotas)
            : new Tenant(
                slug,
                request.name(),
                PlanQuotas.publicSignupPlan(),
                quotas.maxUsers(),
                quotas.maxWorkflows(),
                quotas.maxAiCallsPerMonth());
    tenantRepository.save(tenant);

    String passwordHash = passwordEncoder.encode(request.adminPassword());
    User admin =
        new User(tenant.getId(), email, passwordHash, request.adminFullName(), Role.TENANT_ADMIN);
    userRepository.save(admin);
    passwordPolicyService.remember(tenant.getId(), admin.getId(), passwordHash);

    Instant verificationExpiresAt = null;
    if (tenant.isPendingVerification()) {
      IssuedVerification issued = issueToken(tenant.getId(), email);
      verificationExpiresAt = issued.entity().getExpiresAt();
      deliverVerification(tenant, admin, issued);
    }
    audit(tenant.getId(), AUDIT_REQUESTED, "slug=" + slug);
    count("requested", "none");
    return new TenantSignupResponse(
        tenant.getId(),
        slug,
        tenant.getName(),
        tenant.getPlan(),
        tenant.isActive(),
        tenant.getSignupStatus().name(),
        quotas.maxUsers(),
        quotas.maxWorkflows(),
        quotas.maxAiCallsPerMonth(),
        verificationExpiresAt);
  }

  /** Handles {@code GET /api/v1/tenants/signup/verify?token=…}. */
  @Transactional
  public TenantResponse verify(String rawToken) {
    if (rawToken == null || rawToken.isBlank()) {
      throw new AwapException(
          ErrorCode.TENANT_VERIFICATION_INVALID,
          HttpStatus.NOT_FOUND,
          "Invalid or unknown verification token.");
    }
    TenantVerificationToken token =
        verificationRepository
            .findByTokenHashRls(hash(rawToken.trim()))
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_VERIFICATION_INVALID,
                        HttpStatus.NOT_FOUND,
                        "Invalid or unknown verification token."));
    Instant now = clock.instant();
    if (token.isUsed()) {
      throw new AwapException(
          ErrorCode.TENANT_VERIFICATION_USED,
          HttpStatus.CONFLICT,
          "This verification link has already been used.");
    }
    if (token.isExpired(now)) {
      throw new AwapException(
          ErrorCode.TENANT_VERIFICATION_EXPIRED,
          HttpStatus.GONE,
          "This verification link has expired. Request a new one.");
    }
    if (!verificationRepository.consume(token.getId(), now)) {
      throw new AwapException(
          ErrorCode.TENANT_VERIFICATION_USED,
          HttpStatus.CONFLICT,
          "This verification link has already been used.");
    }
    if (!verificationRepository.activateTenant(token.getTenantId(), now)) {
      Tenant existing =
          tenantRepository
              .findByIdRls(token.getTenantId())
              .orElseThrow(
                  () ->
                      new AwapException(
                          ErrorCode.TENANT_VERIFICATION_INVALID,
                          HttpStatus.NOT_FOUND,
                          "Invalid or unknown verification token."));
      if (existing.isPendingVerification()) {
        throw new AwapException(
            ErrorCode.RESOURCE_CONFLICT,
            HttpStatus.CONFLICT,
            "The tenant could not be activated. Retry or contact support.");
      }
    }
    Tenant tenant =
        tenantRepository
            .findByIdRls(token.getTenantId())
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_NOT_FOUND,
                        HttpStatus.NOT_FOUND,
                        "The tenant was not found."));
    audit(tenant.getId(), AUDIT_VERIFIED, "email=" + mask(token.getEmail()));
    count("verified", "none");
    return toResponse(tenant);
  }

  /** Handles {@code POST /api/v1/tenants/signup/resend} — throttled to one per minute. */
  @Transactional
  public TenantSignupResponse resend(String slug, String email) {
    String normalisedEmail = normaliseEmail(email);
    rateLimiter.checkResend(normalisedEmail);
    String canonicalSlug = normaliseSlug(slug);
    Tenant tenant =
        tenantRepository
            .findBySlugRls(canonicalSlug)
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_VERIFICATION_INVALID,
                        HttpStatus.NOT_FOUND,
                        "Invalid or unknown tenant."));
    if (!tenant.isPendingVerification()) {
      // Already verified: answer like a successful request and send nothing.
      return new TenantSignupResponse(
          tenant.getId(),
          tenant.getSlug(),
          tenant.getName(),
          tenant.getPlan(),
          tenant.isActive(),
          tenant.getSignupStatus().name(),
          tenant.getMaxUsers(),
          tenant.getMaxWorkflows(),
          tenant.getMaxAiCallsPerMonth(),
          null);
    }
    User admin =
        userRepository
            .findByTenantIdAndEmailRls(tenant.getId(), normalisedEmail)
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.TENANT_VERIFICATION_INVALID,
                        HttpStatus.NOT_FOUND,
                        "Invalid or unknown tenant."));
    IssuedVerification issued = issueToken(tenant.getId(), normalisedEmail);
    deliverVerification(tenant, admin, issued);
    audit(tenant.getId(), AUDIT_REQUESTED, "resend=true");
    count("resent", "none");
    return new TenantSignupResponse(
        tenant.getId(),
        tenant.getSlug(),
        tenant.getName(),
        tenant.getPlan(),
        tenant.isActive(),
        tenant.getSignupStatus().name(),
        tenant.getMaxUsers(),
        tenant.getMaxWorkflows(),
        tenant.getMaxAiCallsPerMonth(),
        issued.entity().getExpiresAt());
  }

  private IssuedVerification issueToken(UUID tenantId, String email) {
    byte[] material = new byte[32];
    random.nextBytes(material);
    String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(material);
    TenantVerificationToken token =
        new TenantVerificationToken(
            tenantId, hash(rawToken), email, clock.instant().plus(TOKEN_TTL));
    verificationRepository.save(token);
    return new IssuedVerification(token, rawToken);
  }

  /**
   * Hands the message to the notification channel inside this transaction (issue 522).
   *
   * <p>A delivery failure must not fail the signup: the tenant stays pending and the operator sees
   * {@code outcome="delivery_failed"} on the signup metric, so the address can request a resend.
   * The record itself was already committed with the tenant by the caller's transaction.
   */
  private void deliverVerification(Tenant tenant, User admin, IssuedVerification issued) {
    try {
      // In-process, same transaction: the notification listener writes the delivery row here, so a
      // rollback sends nothing. Identity must not call the notification module directly (module
      // cycle), so the request travels as an application event carrying the raw token.
      events.publishEvent(
          new TenantSignupVerificationRequested(
              tenant.getId(),
              tenant.getSlug(),
              tenant.getName(),
              admin.getFullName(),
              admin.getEmail(),
              issued.entity().getId(),
              issued.rawToken(),
              issued.entity().getExpiresAt()));
    } catch (RuntimeException ex) {
      count("delivery_failed", "channel");
      LOGGER.warn(
          "Tenant verification e-mail could not be enqueued: tenantId={} reason={}",
          tenant.getId(),
          ex.getMessage());
    }
  }

  /** A freshly persisted verification token together with the raw value only the e-mail carries. */
  private record IssuedVerification(TenantVerificationToken entity, String rawToken) {}

  private void audit(UUID tenantId, String action, String detail) {
    verificationRepository.recordSignupAudit(tenantId, action, detail);
  }

  private void count(String outcome, String reason) {
    Counter.builder(SIGNUP_METRIC)
        .description("Public tenant signup attempts")
        .tag("outcome", outcome)
        .tag("reason", reason)
        .register(meterRegistry)
        .increment();
  }

  /** Metric, audit trail and structured log for a rejected attempt; the caller throws. */
  private void recordRejection(String reason, String slug) {
    count("rejected", reason);
    audit(null, AUDIT_REJECTED, "reason=" + reason);
    LOGGER.info("Tenant signup rejected: reason={} slug={}", reason, mask(slug));
  }

  private String normaliseSlug(String raw) {
    try {
      return TenantSlug.normalise(raw);
    } catch (TenantSlug.Invalid invalid) {
      count("rejected", invalid.violation().name().toLowerCase(Locale.ROOT));
      audit(null, AUDIT_REJECTED, "reason=" + invalid.violation().name());
      ErrorCode code =
          invalid.violation() == TenantSlug.Violation.RESERVED
              ? ErrorCode.TENANT_SLUG_RESERVED
              : ErrorCode.TENANT_SLUG_INVALID;
      throw new AwapException(code, HttpStatus.BAD_REQUEST, invalid.getMessage());
    }
  }

  private static String normaliseEmail(String email) {
    return Optional.ofNullable(email)
        .map(value -> value.trim().toLowerCase(Locale.ROOT))
        .orElse("");
  }

  private static String mask(String value) {
    int at = value.indexOf('@');
    return at > 1 ? value.charAt(0) + "***" + value.substring(at) : "**";
  }

  private static String hash(String value) {
    return HexFormat.of().formatHex(digest("SHA-256", value.getBytes(StandardCharsets.UTF_8)));
  }

  /** Extracted so the unreachable-in-practice "unknown algorithm" path stays testable. */
  static byte[] digest(String algorithm, byte[] input) {
    try {
      return MessageDigest.getInstance(algorithm).digest(input);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("The JVM must ship " + algorithm + ".", e);
    }
  }

  private static TenantResponse toResponse(Tenant tenant) {
    return new TenantResponse(
        tenant.getId(),
        tenant.getSlug(),
        tenant.getName(),
        tenant.getPlan(),
        tenant.getMaxUsers(),
        tenant.getMaxWorkflows(),
        tenant.getMaxAiCallsPerMonth(),
        tenant.isActive());
  }
}
