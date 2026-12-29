package com.awap.retention.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.retention.application.RetentionPolicyService;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionDryRun;
import com.awap.retention.domain.RetentionPolicy;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-admin retention policy and dry-run endpoints (issue 654).
 *
 * <p>Every endpoint requires {@code USER_MANAGE}; the service additionally requires an admin role
 * and rejects a foreign tenant unless the caller is a system administrator. The dry run returns
 * counts and cutoffs only, never row contents.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/retention")
public class RetentionController {

  private final RetentionPolicyService service;

  public RetentionController(RetentionPolicyService service) {
    this.service = service;
  }

  @GetMapping("/policies")
  public List<RetentionPolicyResponse> policies(
      @RequestParam(name = "tenantId", required = false) UUID tenantId) {
    TenantContext.Context context = context();
    UUID target = tenantOrDefault(tenantId, context);
    return service.list(target, context.tenantId(), context.role()).stream()
        .map(RetentionPolicyResponse::from)
        .toList();
  }

  @PutMapping("/policies/{dataClass}")
  public RetentionPolicyResponse update(
      @PathVariable String dataClass,
      @RequestParam(name = "tenantId", required = false) UUID tenantId,
      @RequestBody UpdateRequest request) {
    TenantContext.Context context = context();
    UUID target = tenantOrDefault(tenantId, context);
    return RetentionPolicyResponse.from(
        service.update(
            target,
            context.tenantId(),
            context.role(),
            context.userId(),
            parseClass(dataClass),
            request.retentionDays()));
  }

  @GetMapping("/dry-run")
  public DryRunResponse dryRun(@RequestParam(name = "tenantId", required = false) UUID tenantId) {
    TenantContext.Context context = context();
    UUID target = tenantOrDefault(tenantId, context);
    return DryRunResponse.from(service.dryRun(target, context.tenantId(), context.role()));
  }

  private static RetentionDataClass parseClass(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("dataClass is required.");
    }
    try {
      return RetentionDataClass.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException invalid) {
      throw AwapException.validation("dataClass is not supported: " + raw);
    }
  }

  private static UUID tenantOrDefault(UUID requested, TenantContext.Context context) {
    return requested == null ? context.tenantId() : requested;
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

  public record UpdateRequest(Integer retentionDays) {}

  public record RetentionPolicyResponse(
      String dataClass, int retentionDays, int defaultRetentionDays) {

    static RetentionPolicyResponse from(RetentionPolicy policy) {
      return new RetentionPolicyResponse(
          policy.dataClass().name(),
          policy.retentionDays(),
          policy.dataClass().defaultRetentionDays());
    }
  }

  public record ClassCountResponse(
      String dataClass,
      int retentionDays,
      int defaultRetentionDays,
      Instant cutoff,
      int eligibleCount) {

    static ClassCountResponse from(RetentionDryRun.ClassPreview preview) {
      return new ClassCountResponse(
          preview.dataClass().name(),
          preview.retentionDays(),
          preview.defaultRetentionDays(),
          preview.cutoff(),
          preview.eligibleCount());
    }
  }

  public record DryRunResponse(
      UUID tenantId, Instant generatedAt, List<ClassCountResponse> classes) {

    static DryRunResponse from(RetentionDryRun dryRun) {
      return new DryRunResponse(
          dryRun.tenantId(),
          dryRun.generatedAt(),
          dryRun.classes().stream().map(ClassCountResponse::from).toList());
    }
  }
}
