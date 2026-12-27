package com.awap.privacy.interfaces.api;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.TenantContext;
import com.awap.privacy.application.DataSubjectRequestService;
import com.awap.privacy.application.ErasureOutcome;
import com.awap.privacy.application.ErasureRequestRateLimiter;
import com.awap.privacy.application.ErasureService;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.domain.ErasureEvidence;
import java.time.Instant;
import java.util.Locale;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Tenant-admin and platform-admin endpoints for data subject requests (issue 651).
 *
 * <p>Every endpoint requires {@code USER_MANAGE}; the service additionally requires an admin role
 * and verifies that the tenant matches the caller's tenant unless the caller is a system
 * administrator. State-changing calls carry the project's CSRF cookie requirement, and the actor is
 * rate limited. Erasure is irreversible, so the endpoints never accept the subject's data in the
 * response: only ids, status, timestamps and the per-table counts.
 */
@RestController
@PreAuthorize("hasAuthority('USER_MANAGE')")
@RequestMapping("/api/v1/admin/data-subject-requests")
public class DataSubjectRequestController {

  private final DataSubjectRequestService requestService;
  private final ErasureService erasureService;
  private final ErasureRequestRateLimiter rateLimiter;

  public DataSubjectRequestController(
      DataSubjectRequestService requestService,
      ErasureService erasureService,
      ErasureRequestRateLimiter rateLimiter) {
    this.requestService = requestService;
    this.erasureService = erasureService;
    this.rateLimiter = rateLimiter;
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public DataSubjectRequestResponse create(
      @RequestParam(name = "tenantId", required = false) UUID tenantId,
      @RequestBody CreateRequest request) {
    TenantContext.Context context = context();
    rateLimiter.check(context.userId());
    DataSubjectRequest created =
        requestService.create(
            tenantOrDefault(tenantId, context),
            context.tenantId(),
            context.role(),
            context.userId(),
            request.subjectId(),
            parseType(request.type()));
    return DataSubjectRequestResponse.from(created);
  }

  @PostMapping("/{requestId}/verify")
  public ResponseEntity<DataSubjectRequestResponse> verify(
      @PathVariable UUID requestId,
      @RequestParam(name = "tenantId", required = false) UUID tenantId) {
    TenantContext.Context context = context();
    rateLimiter.check(context.userId());
    DataSubjectRequest verified =
        requestService.verify(
            tenantOrDefault(tenantId, context),
            context.tenantId(),
            context.role(),
            context.userId(),
            requestId);
    return ResponseEntity.ok(DataSubjectRequestResponse.from(verified));
  }

  @PostMapping("/{requestId}/execute")
  public ResponseEntity<ErasureResponse> execute(
      @PathVariable UUID requestId,
      @RequestParam(name = "tenantId", required = false) UUID tenantId) {
    TenantContext.Context context = context();
    rateLimiter.check(context.userId());
    ErasureOutcome outcome =
        erasureService.execute(
            tenantOrDefault(tenantId, context),
            context.tenantId(),
            context.role(),
            context.userId(),
            requestId);
    return ResponseEntity.ok(ErasureResponse.from(outcome));
  }

  @GetMapping("/{requestId}")
  public ResponseEntity<DataSubjectRequestResponse> get(
      @PathVariable UUID requestId,
      @RequestParam(name = "tenantId", required = false) UUID tenantId) {
    TenantContext.Context context = context();
    return ResponseEntity.ok(
        DataSubjectRequestResponse.from(
            requestService.get(
                tenantOrDefault(tenantId, context),
                context.tenantId(),
                context.role(),
                requestId)));
  }

  private static DataSubjectRequestType parseType(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("type is required.");
    }
    try {
      return DataSubjectRequestType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation("type is not supported: " + raw);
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

  public record CreateRequest(UUID subjectId, String type) {}

  public record DataSubjectRequestResponse(
      UUID id,
      UUID tenantId,
      UUID subjectId,
      String type,
      String status,
      UUID requestedBy,
      Instant requestedAt,
      UUID verifiedBy,
      Instant verifiedAt,
      Instant completedAt,
      String failureReason) {

    static DataSubjectRequestResponse from(DataSubjectRequest request) {
      return new DataSubjectRequestResponse(
          request.id(),
          request.tenantId(),
          request.subjectId(),
          request.type().name(),
          request.status().name(),
          request.requestedBy(),
          request.requestedAt(),
          request.verifiedBy(),
          request.verifiedAt(),
          request.completedAt(),
          request.failureReason());
    }
  }

  public record EvidenceResponse(
      String subjectReference,
      Instant erasedAt,
      UUID actorId,
      Map<String, Integer> tableCounts,
      int totalRows) {

    static EvidenceResponse from(ErasureEvidence evidence) {
      return new EvidenceResponse(
          evidence.subjectReference(),
          evidence.erasedAt(),
          evidence.actorId(),
          evidence.tableCounts(),
          evidence.totalRows());
    }
  }

  public record ErasureResponse(DataSubjectRequestResponse request, EvidenceResponse evidence) {

    static ErasureResponse from(ErasureOutcome outcome) {
      return new ErasureResponse(
          DataSubjectRequestResponse.from(outcome.request()),
          outcome.evidence() == null ? null : EvidenceResponse.from(outcome.evidence()));
    }
  }
}
