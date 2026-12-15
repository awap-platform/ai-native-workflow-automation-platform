package com.awap.identity.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.application.SsoProviderService;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.identity.interfaces.dto.SsoProviderRequest;
import com.awap.identity.interfaces.dto.SsoProviderResponse;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** Tenant-admin SSO provider management; every route requires {@code USER_MANAGE}. */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/sso-providers")
public class SsoProviderAdminController {

  private final SsoProviderService providerService;

  public SsoProviderAdminController(SsoProviderService providerService) {
    this.providerService = providerService;
  }

  @GetMapping
  public ResponseEntity<List<SsoProviderResponse>> list() {
    return ResponseEntity.ok(providerService.list(context().tenantId()));
  }

  @PostMapping
  public ResponseEntity<SsoProviderResponse> create(@RequestBody SsoProviderRequest request) {
    TenantContext.Context context = context();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(providerService.create(context.tenantId(), context.userId(), request));
  }

  @PutMapping("/{providerId}")
  public ResponseEntity<SsoProviderResponse> update(
      @PathVariable UUID providerId, @RequestBody SsoProviderRequest request) {
    TenantContext.Context context = context();
    return ResponseEntity.ok(
        providerService.update(context.tenantId(), context.userId(), providerId, request));
  }

  @DeleteMapping("/{providerId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void delete(@PathVariable UUID providerId) {
    TenantContext.Context context = context();
    providerService.delete(context.tenantId(), context.userId(), providerId);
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
}
