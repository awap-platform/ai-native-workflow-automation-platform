package com.awap.identity.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.SignupProofOfWork;
import com.awap.identity.application.TenantService;
import com.awap.identity.application.TenantSignupService;
import com.awap.identity.infrastructure.security.ClientIpResolver;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.identity.interfaces.dto.InvitationResponse;
import com.awap.identity.interfaces.dto.InviteUserRequest;
import com.awap.identity.interfaces.dto.LimitsRequest;
import com.awap.identity.interfaces.dto.ResendVerificationRequest;
import com.awap.identity.interfaces.dto.TenantRequest;
import com.awap.identity.interfaces.dto.TenantResponse;
import com.awap.identity.interfaces.dto.TenantSignupResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Tenant on-boarding and quota management endpoints. */
@RestController
@RequestMapping("/api/v1/tenants")
public class TenantController {

  private final TenantService tenantService;
  private final TenantSignupService signupService;
  private final ClientIpResolver clientIpResolver;

  public TenantController(
      TenantService tenantService,
      TenantSignupService signupService,
      ClientIpResolver clientIpResolver) {
    this.tenantService = tenantService;
    this.signupService = signupService;
    this.clientIpResolver = clientIpResolver;
  }

  /**
   * Public signup (issue #424): the tenant starts in {@code PENDING_VERIFICATION}, so the answer is
   * {@code 202 Accepted} rather than {@code 201 Created} — nothing is usable yet.
   */
  @PostMapping
  public ResponseEntity<?> create(
      @Valid @RequestBody TenantRequest request,
      @RequestHeader(value = SignupProofOfWork.HEADER, required = false) String proof,
      HttpServletRequest httpRequest) {
    TenantSignupResponse signup =
        signupService.request(request, clientIpResolver.rateLimitKey(httpRequest), proof);
    if (signup.active()) {
      // Verification is disabled for this environment (local stack, CI): keep the historical
      // 201/TenantResponse contract instead of breaking existing clients.
      return ResponseEntity.status(HttpStatus.CREATED)
          .body(
              new TenantResponse(
                  signup.id(),
                  signup.slug(),
                  signup.name(),
                  signup.plan(),
                  signup.maxUsers(),
                  signup.maxWorkflows(),
                  signup.maxAiCallsPerMonth(),
                  true));
    }
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(signup);
  }

  /** Activates a pending signup with the single-use token from the verification e-mail. */
  @GetMapping("/signup/verify")
  public ResponseEntity<TenantResponse> verify(@RequestParam("token") String token) {
    return ResponseEntity.ok(signupService.verify(token));
  }

  /** Re-sends the verification e-mail, throttled to one per minute per address. */
  @PostMapping("/signup/resend")
  public ResponseEntity<TenantSignupResponse> resend(
      @Valid @RequestBody ResendVerificationRequest request) {
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .body(signupService.resend(request.slug(), request.email()));
  }

  @GetMapping("/{id}")
  public ResponseEntity<TenantResponse> get(@PathVariable UUID id) {
    return ResponseEntity.ok(tenantService.getTenant(id, currentTenantId(), currentRole()));
  }

  @PutMapping("/{id}/limits")
  public ResponseEntity<TenantResponse> updateLimits(
      @PathVariable UUID id, @Valid @RequestBody LimitsRequest request) {
    return ResponseEntity.ok(
        tenantService.updateLimits(id, request, currentTenantId(), currentRole()));
  }

  @PostMapping("/{id}/invitations")
  public ResponseEntity<InvitationResponse> invite(
      @PathVariable UUID id, @Valid @RequestBody InviteUserRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            tenantService.inviteUser(
                id, request, currentTenantId(), currentRole(), currentUserId()));
  }

  private UUID currentTenantId() {
    return TenantContext.current()
        .map(TenantContext.Context::tenantId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }

  private String currentRole() {
    return TenantContext.current()
        .map(TenantContext.Context::role)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }

  private UUID currentUserId() {
    return TenantContext.current()
        .map(TenantContext.Context::userId)
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }
}
