package com.awap.notification.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.NotificationPreferenceService;
import com.awap.notification.application.NotificationPreferenceService.PreferenceEntry;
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

/** Tenant-admin notification channel preferences (issue 633). */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/notification-preferences")
public class NotificationPreferenceController {

  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private final NotificationPreferenceService service;

  public NotificationPreferenceController(NotificationPreferenceService service) {
    this.service = service;
  }

  @GetMapping
  public ResponseEntity<NotificationPreferencesResponse> get() {
    TenantContext.Context context = context();
    requireAdmin(context);
    return ResponseEntity.ok(respond(context.tenantId()));
  }

  @PutMapping
  public ResponseEntity<NotificationPreferencesResponse> update(
      @RequestBody NotificationPreferencesRequest request) {
    TenantContext.Context context = context();
    requireAdmin(context);
    UUID target = request.tenantId() == null ? context.tenantId() : request.tenantId();
    if (!target.equals(context.tenantId()) && !"SYSTEM_ADMIN".equals(context.role())) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
    service.update(target, context.userId(), request.preferences());
    return ResponseEntity.ok(respond(target));
  }

  private NotificationPreferencesResponse respond(UUID tenantId) {
    return new NotificationPreferencesResponse(
        tenantId,
        service.defaults(),
        service.overrides(tenantId).stream()
            .map(
                row ->
                    new PreferenceEntry(row.category().name(), row.channel().name(), row.enabled()))
            .toList());
  }

  private static void requireAdmin(TenantContext.Context context) {
    if (context.role() == null || !ADMIN_ROLES.contains(context.role())) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only tenant admins can manage notification preferences.");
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

  public record NotificationPreferencesRequest(UUID tenantId, List<PreferenceEntry> preferences) {}

  public record NotificationPreferencesResponse(
      UUID tenantId, List<PreferenceEntry> defaults, List<PreferenceEntry> preferences) {}
}
