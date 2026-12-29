package com.awap.dr.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.dr.application.ErasureWindowService;
import com.awap.dr.domain.ErasureWindow;
import com.awap.identity.infrastructure.security.TenantContext;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform-admin query for the restore erasure window (issue 655).
 *
 * <p>The minimum allowed restore point is the latest completed erasure for the tenant; the restore
 * tooling refuses any backup or PITR target before it unless an audited override is recorded.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/platform/erasure-window")
public class ErasureWindowController {

  private final ErasureWindowService service;

  public ErasureWindowController(ErasureWindowService service) {
    this.service = service;
  }

  @GetMapping("/{tenantId}")
  public ErasureWindowResponse get(@PathVariable UUID tenantId) {
    TenantContext.Context context =
        TenantContext.current()
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.UNAUTHORIZED,
                        HttpStatus.UNAUTHORIZED,
                        "Authentication is required."));
    ErasureWindow window = service.minimumRestorePoint(tenantId, context.role());
    return new ErasureWindowResponse(window.tenantId(), window.minimumRestorePoint());
  }

  public record ErasureWindowResponse(UUID tenantId, Instant minimumRestorePoint) {}
}
