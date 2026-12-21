package com.awap.notification.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.SlaContactPolicyService;
import com.awap.notification.domain.SlaContactPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-admin SLA contact policy (issue 628): reads and replaces the recipients and channel
 * preference used for customer SLA warnings and breach notifications. Requires {@code USER_MANAGE}
 * and a tenant or system administrator role; a tenant admin cannot target another tenant.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/sla-contact-policy")
public class SlaContactPolicyController {

  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private final SlaContactPolicyService policyService;

  public SlaContactPolicyController(SlaContactPolicyService policyService) {
    this.policyService = policyService;
  }

  @GetMapping
  public ResponseEntity<SlaContactPolicyResponse> get() {
    TenantContext.Context context = context();
    requireAdmin(context);
    return ResponseEntity.ok(toResponse(policyService.get(context.tenantId())));
  }

  @PutMapping
  public ResponseEntity<SlaContactPolicyResponse> update(
      @RequestBody SlaContactPolicyRequest request) {
    TenantContext.Context context = context();
    requireAdmin(context);
    UUID targetTenant = request.tenantId() == null ? context.tenantId() : request.tenantId();
    if (!targetTenant.equals(context.tenantId()) && !"SYSTEM_ADMIN".equals(context.role())) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
    SlaContactPolicy saved =
        policyService.update(
            targetTenant, context.userId(), request.recipientUserIds(), request.channel());
    return ResponseEntity.ok(toResponse(saved));
  }

  private static void requireAdmin(TenantContext.Context context) {
    if (context.role() == null || !ADMIN_ROLES.contains(context.role())) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Only tenant admins can manage SLA contacts.");
    }
  }

  private static TenantContext.Context context() {
    return TenantContext.current()
        .orElseThrow(
            () ->
                new AwapException(
                    ErrorCode.UNAUTHORIZED,
                    HttpStatus.UNAUTHORIZED,
                    "Authentication is required."));
  }

  private static SlaContactPolicyResponse toResponse(SlaContactPolicy policy) {
    return new SlaContactPolicyResponse(
        policy.tenantId(),
        policy.recipientUserIds(),
        policy.channel() == null ? null : policy.channel().name(),
        policy.updatedAt());
  }

  /** Update payload; a null tenantId targets the caller's tenant. */
  public record SlaContactPolicyRequest(
      UUID tenantId, List<UUID> recipientUserIds, String channel) {}

  /** Stored policy representation. */
  public record SlaContactPolicyResponse(
      UUID tenantId, List<UUID> recipientUserIds, String channel, Instant updatedAt) {}
}
