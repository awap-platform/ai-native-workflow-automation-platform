package com.awap.incident.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.incident.application.IncidentService;
import com.awap.incident.domain.Incident;
import com.awap.incident.domain.IncidentEvent;
import com.awap.incident.domain.IncidentImpact;
import com.awap.incident.domain.IncidentSeverity;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-scoped incident endpoints (issue 630). Only tenant or system administrators can read or
 * mutate incidents; the tenant id always comes from the authenticated session, and an incident of
 * another tenant resolves to 404.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/incidents")
public class IncidentController {

  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private final IncidentService service;

  public IncidentController(IncidentService service) {
    this.service = service;
  }

  @PostMapping
  public ResponseEntity<IncidentDetailResponse> create(@RequestBody IncidentRequest request) {
    TenantContext.Context context = adminContext();
    Incident incident =
        service.create(
            context.tenantId(),
            context.userId(),
            request.title(),
            request.summary(),
            parseImpacts(request.impact()),
            parseSeverity(request.overrideSeverity()),
            request.overrideJustification());
    return ResponseEntity.status(HttpStatus.CREATED).body(detail(context.tenantId(), incident));
  }

  @GetMapping
  public ResponseEntity<List<IncidentSummaryResponse>> list() {
    TenantContext.Context context = adminContext();
    return ResponseEntity.ok(
        service.list(context.tenantId()).stream().map(IncidentController::summary).toList());
  }

  @GetMapping("/{id}")
  public ResponseEntity<IncidentDetailResponse> get(@PathVariable UUID id) {
    TenantContext.Context context = adminContext();
    return ResponseEntity.ok(detail(context.tenantId(), service.require(context.tenantId(), id)));
  }

  @PutMapping("/{id}")
  public ResponseEntity<IncidentDetailResponse> update(
      @PathVariable UUID id, @RequestBody IncidentRequest request) {
    TenantContext.Context context = adminContext();
    Incident incident =
        service.update(
            context.tenantId(),
            id,
            context.userId(),
            request.title(),
            request.summary(),
            parseImpacts(request.impact()),
            parseSeverity(request.overrideSeverity()),
            request.overrideJustification());
    return ResponseEntity.ok(detail(context.tenantId(), incident));
  }

  @PostMapping("/{id}/acknowledge")
  public ResponseEntity<IncidentDetailResponse> acknowledge(@PathVariable UUID id) {
    TenantContext.Context context = adminContext();
    return ResponseEntity.ok(
        detail(context.tenantId(), service.acknowledge(context.tenantId(), id, context.userId())));
  }

  @PostMapping("/{id}/resolve")
  public ResponseEntity<IncidentDetailResponse> resolve(@PathVariable UUID id) {
    TenantContext.Context context = adminContext();
    return ResponseEntity.ok(
        detail(context.tenantId(), service.resolve(context.tenantId(), id, context.userId())));
  }

  @PostMapping("/{id}/close")
  public ResponseEntity<IncidentDetailResponse> close(@PathVariable UUID id) {
    TenantContext.Context context = adminContext();
    return ResponseEntity.ok(
        detail(context.tenantId(), service.close(context.tenantId(), id, context.userId())));
  }

  @PostMapping("/{id}/notes")
  public ResponseEntity<IncidentDetailResponse> appendNote(
      @PathVariable UUID id, @RequestBody IncidentNoteRequest request) {
    TenantContext.Context context = adminContext();
    Incident incident =
        service.appendNote(context.tenantId(), id, context.userId(), request.note());
    return ResponseEntity.ok(detail(context.tenantId(), incident));
  }

  private IncidentDetailResponse detail(UUID tenantId, Incident incident) {
    List<IncidentEventResponse> timeline =
        service.timeline(tenantId, incident.id()).stream()
            .map(IncidentController::eventResponse)
            .toList();
    return new IncidentDetailResponse(summary(incident), timeline);
  }

  private static IncidentSummaryResponse summary(Incident incident) {
    return new IncidentSummaryResponse(
        incident.id(),
        incident.tenantId(),
        incident.title(),
        incident.summary(),
        incident.severity().name(),
        incident.defaultSeverity().name(),
        incident.overrideApplied(),
        incident.overrideJustification(),
        incident.impacts().stream().map(Enum::name).sorted().toList(),
        incident.status().name(),
        incident.openedAt(),
        incident.acknowledgedAt(),
        incident.resolvedAt(),
        incident.closedAt(),
        incident.responseDueAt(),
        incident.resolutionDueAt(),
        incident.version(),
        incident.createdAt(),
        incident.updatedAt());
  }

  private static IncidentEventResponse eventResponse(IncidentEvent event) {
    return new IncidentEventResponse(
        event.id(), event.eventType().name(), event.actorId(), event.detail(), event.occurredAt());
  }

  private static List<IncidentImpact> parseImpacts(List<String> raw) {
    if (raw == null) {
      return List.of();
    }
    List<IncidentImpact> impacts = new ArrayList<>();
    for (String value : raw) {
      if (value == null || value.isBlank()) {
        throw new AwapException(
            ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "Impact must not be blank.");
      }
      try {
        impacts.add(IncidentImpact.valueOf(value.trim().toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException ex) {
        throw new AwapException(
            ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "Unknown impact: " + value);
      }
    }
    return impacts;
  }

  private static IncidentSeverity parseSeverity(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return IncidentSeverity.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "Unknown severity: " + raw);
    }
  }

  private static TenantContext.Context adminContext() {
    TenantContext.Context context =
        TenantContext.current()
            .orElseThrow(
                () ->
                    new AwapException(
                        ErrorCode.UNAUTHORIZED,
                        HttpStatus.UNAUTHORIZED,
                        "Authentication is required."));
    if (context.role() == null || !ADMIN_ROLES.contains(context.role())) {
      throw new AwapException(
          ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Only tenant admins can manage incidents.");
    }
    return context;
  }

  /** Create or update payload; {@code impact} holds {@link IncidentImpact} names. */
  public record IncidentRequest(
      String title,
      String summary,
      List<String> impact,
      String overrideSeverity,
      String overrideJustification) {}

  /** Timeline note payload. */
  public record IncidentNoteRequest(String note) {}

  /** Incident summary fields. */
  public record IncidentSummaryResponse(
      UUID id,
      UUID tenantId,
      String title,
      String summary,
      String severity,
      String defaultSeverity,
      boolean overrideApplied,
      String overrideJustification,
      List<String> impact,
      String status,
      Instant openedAt,
      Instant acknowledgedAt,
      Instant resolvedAt,
      Instant closedAt,
      Instant responseDueAt,
      Instant resolutionDueAt,
      long version,
      Instant createdAt,
      Instant updatedAt) {}

  /** Incident with its append-only timeline. */
  public record IncidentDetailResponse(
      IncidentSummaryResponse incident, List<IncidentEventResponse> timeline) {}

  /** One timeline row. */
  public record IncidentEventResponse(
      UUID id, String eventType, UUID actorId, String detail, Instant occurredAt) {}
}
