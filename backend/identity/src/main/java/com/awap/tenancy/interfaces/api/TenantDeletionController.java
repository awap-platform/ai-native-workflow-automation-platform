package com.awap.tenancy.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.tenancy.application.TenantDeletionService;
import com.awap.tenancy.application.TenantDeletionService.DeletionRequestCreated;
import com.awap.tenancy.application.TenantDeletionService.TenantDeletionStatusView;
import com.awap.tenancy.application.TenantPurgeOutcome;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Platform-admin tenant deletion endpoints (issue 652).
 *
 * <p>Every endpoint requires {@code USER_MANAGE} and the service requires {@code SYSTEM_ADMIN}. The
 * request endpoint answers with the one-time confirmation token; the confirm endpoint needs that
 * token and the elapsed cooling-off window. State-changing calls carry the project's CSRF cookie
 * requirement. Responses never contain tenant data: ids, states, timestamps, counts.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/platform/tenant-deletions")
public class TenantDeletionController {

  private final TenantDeletionService service;

  public TenantDeletionController(TenantDeletionService service) {
    this.service = service;
  }

  @PostMapping("/{tenantId}")
  @ResponseStatus(HttpStatus.CREATED)
  public DeletionCreatedResponse request(@PathVariable UUID tenantId) {
    TenantContext.Context context = context();
    DeletionRequestCreated created =
        service.requestDeletion(context.role(), context.userId(), tenantId);
    return new DeletionCreatedResponse(
        RequestView.from(created.request()), created.confirmationToken());
  }

  @PostMapping("/{tenantId}/confirm")
  public ResponseEntity<DeletionOutcomeResponse> confirm(
      @PathVariable UUID tenantId, @RequestBody ConfirmRequest request) {
    TenantContext.Context context = context();
    TenantPurgeOutcome outcome =
        service.confirmDeletion(context.role(), tenantId, request.confirmationToken());
    return ResponseEntity.ok(DeletionOutcomeResponse.from(outcome));
  }

  @GetMapping("/{tenantId}")
  public ResponseEntity<DeletionStatusResponse> status(@PathVariable UUID tenantId) {
    TenantContext.Context context = context();
    return ResponseEntity.ok(DeletionStatusResponse.from(service.status(context.role(), tenantId)));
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

  public record ConfirmRequest(String confirmationToken) {}

  public record RequestView(
      UUID id,
      UUID tenantId,
      String status,
      Instant requestedAt,
      Instant executeAfter,
      Instant completedAt,
      String failureReason) {

    static RequestView from(TenantDeletionRequest request) {
      return new RequestView(
          request.id(),
          request.tenantId(),
          request.status().name(),
          request.requestedAt(),
          request.executeAfter(),
          request.completedAt(),
          request.failureReason());
    }
  }

  public record EvidenceView(
      Instant deletedAt,
      UUID actorId,
      Map<String, Integer> tableCounts,
      Map<String, Integer> objectCounts,
      int totalRows,
      int totalObjects) {

    static EvidenceView from(TenantDeletionEvidence evidence) {
      return new EvidenceView(
          evidence.deletedAt(),
          evidence.actorId(),
          evidence.tableCounts(),
          evidence.objectCounts(),
          evidence.totalRows(),
          evidence.totalObjects());
    }
  }

  public record DeletionCreatedResponse(RequestView request, String confirmationToken) {}

  public record DeletionOutcomeResponse(RequestView request, EvidenceView evidence) {

    static DeletionOutcomeResponse from(TenantPurgeOutcome outcome) {
      return new DeletionOutcomeResponse(
          RequestView.from(outcome.request()),
          outcome.evidence() == null ? null : EvidenceView.from(outcome.evidence()));
    }
  }

  public record DeletionStatusResponse(
      UUID tenantId, String state, RequestView request, EvidenceView evidence) {

    static DeletionStatusResponse from(TenantDeletionStatusView view) {
      return new DeletionStatusResponse(
          view.tenantId(),
          view.state().name(),
          view.request() == null ? null : RequestView.from(view.request()),
          view.evidence() == null ? null : EvidenceView.from(view.evidence()));
    }
  }
}
