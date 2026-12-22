package com.awap.notification.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.notification.application.ChatDestinationService;
import com.awap.notification.domain.ChatDestination;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Tenant admin Slack and Teams webhook destinations (issue 634). */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/chat-destinations")
public class ChatDestinationController {

  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private final ChatDestinationService service;

  public ChatDestinationController(ChatDestinationService service) {
    this.service = service;
  }

  @GetMapping
  public ResponseEntity<List<ChatDestinationResponse>> list() {
    TenantContext.Context context = context();
    requireAdmin(context);
    return ResponseEntity.ok(
        service.list(context.tenantId()).stream()
            .map(ChatDestinationController::toResponse)
            .toList());
  }

  @PostMapping
  public ResponseEntity<ChatDestinationResponse> create(
      @RequestBody ChatDestinationRequest request) {
    TenantContext.Context context = context();
    requireAdmin(context);
    UUID target = targetTenant(context, request.tenantId());
    ChatDestination created =
        service.create(
            target, context.userId(), request.channel(), request.name(), request.webhookUrl());
    return ResponseEntity.status(HttpStatus.CREATED).body(toResponse(created));
  }

  @PutMapping("/{id}")
  public ResponseEntity<ChatDestinationResponse> update(
      @PathVariable("id") String id, @RequestBody ChatDestinationRequest request) {
    TenantContext.Context context = context();
    requireAdmin(context);
    UUID target = targetTenant(context, request.tenantId());
    ChatDestination updated =
        service.update(
            target,
            context.userId(),
            uuid(id),
            request.channel(),
            request.name(),
            request.webhookUrl(),
            request.enabled());
    return ResponseEntity.ok(toResponse(updated));
  }

  @PatchMapping("/{id}/toggle")
  public ResponseEntity<ChatDestinationResponse> toggle(@PathVariable("id") String id) {
    TenantContext.Context context = context();
    requireAdmin(context);
    return ResponseEntity.ok(
        toResponse(service.toggle(context.tenantId(), context.userId(), uuid(id))));
  }

  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable("id") String id) {
    TenantContext.Context context = context();
    requireAdmin(context);
    service.delete(context.tenantId(), context.userId(), uuid(id));
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/test")
  public ResponseEntity<TestConnectionResponse> testConnection(
      @RequestBody TestConnectionRequest request) {
    TenantContext.Context context = context();
    requireAdmin(context);
    ChatDestinationService.TestResult result =
        service.testConnection(
            context.tenantId(), context.userId(), request.channel(), request.webhookUrl());
    return ResponseEntity.ok(new TestConnectionResponse(result.ok(), result.detail()));
  }

  @PostMapping("/{id}/test")
  public ResponseEntity<TestConnectionResponse> testDestination(@PathVariable("id") String id) {
    TenantContext.Context context = context();
    requireAdmin(context);
    ChatDestinationService.TestResult result =
        service.testDestination(context.tenantId(), context.userId(), uuid(id));
    return ResponseEntity.ok(new TestConnectionResponse(result.ok(), result.detail()));
  }

  private static UUID targetTenant(TenantContext.Context context, UUID requested) {
    UUID target = requested == null ? context.tenantId() : requested;
    if (!target.equals(context.tenantId()) && !"SYSTEM_ADMIN".equals(context.role())) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
    return target;
  }

  private static void requireAdmin(TenantContext.Context context) {
    if (context.role() == null || !ADMIN_ROLES.contains(context.role())) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only tenant admins can manage chat destinations.");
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

  private static UUID uuid(String raw) {
    try {
      return UUID.fromString(raw);
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("The chat destination id must be a UUID.");
    }
  }

  static ChatDestinationResponse toResponse(ChatDestination destination) {
    return new ChatDestinationResponse(
        destination.id(),
        destination.channel().name(),
        destination.name(),
        ChatDestinationService.mask(destination.webhookUrl()),
        destination.enabled(),
        destination.createdAt(),
        destination.updatedAt());
  }

  public record ChatDestinationRequest(
      UUID tenantId, String channel, String name, String webhookUrl, Boolean enabled) {}

  public record ChatDestinationResponse(
      UUID id,
      String channel,
      String name,
      String webhookMasked,
      boolean enabled,
      Instant createdAt,
      Instant updatedAt) {}

  public record TestConnectionRequest(String channel, String webhookUrl) {}

  public record TestConnectionResponse(boolean ok, String detail) {}
}
