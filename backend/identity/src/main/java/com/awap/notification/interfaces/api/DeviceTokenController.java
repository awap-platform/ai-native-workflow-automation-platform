package com.awap.notification.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.DeviceTokenService;
import com.awap.notification.application.DeviceTokenService.DeviceTokenView;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Caller-scoped mobile device token registration, refresh, listing and revocation. */
@RestController
@RequestMapping("/api/v1/device-tokens")
public class DeviceTokenController {

  private final DeviceTokenService deviceTokenService;

  public DeviceTokenController(DeviceTokenService deviceTokenService) {
    this.deviceTokenService = deviceTokenService;
  }

  @PostMapping
  @PreAuthorize("hasAuthority('INSTANCE_READ')")
  public ResponseEntity<DeviceTokenView> register(@RequestBody DeviceTokenRequest request) {
    Caller caller = caller();
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            deviceTokenService.register(
                caller.tenantId(), caller.userId(), request.platform(), request.token()));
  }

  @PostMapping("/refresh")
  @PreAuthorize("hasAuthority('INSTANCE_READ')")
  public ResponseEntity<DeviceTokenView> refresh(@RequestBody DeviceTokenRequest request) {
    Caller caller = caller();
    return ResponseEntity.ok(
        deviceTokenService.refresh(
            caller.tenantId(), caller.userId(), request.platform(), request.token()));
  }

  @GetMapping
  @PreAuthorize("hasAuthority('INSTANCE_READ')")
  public ResponseEntity<List<DeviceTokenView>> list() {
    Caller caller = caller();
    return ResponseEntity.ok(deviceTokenService.list(caller.tenantId(), caller.userId()));
  }

  @DeleteMapping("/{id}")
  @PreAuthorize("hasAuthority('INSTANCE_READ')")
  public ResponseEntity<Void> revoke(@PathVariable("id") String id) {
    Caller caller = caller();
    deviceTokenService.revoke(caller.tenantId(), caller.userId(), tokenId(id));
    return ResponseEntity.noContent().build();
  }

  private Caller caller() {
    TenantContext.Context context =
        TenantContext.current()
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.UNAUTHORIZED,
                        HttpStatus.UNAUTHORIZED,
                        "Authentication is required."));
    return new Caller(context.tenantId(), context.userId());
  }

  private static UUID tokenId(String raw) {
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("The device token id must be a UUID.");
    }
  }

  private record Caller(UUID tenantId, UUID userId) {}

  public record DeviceTokenRequest(String platform, String token) {}
}
