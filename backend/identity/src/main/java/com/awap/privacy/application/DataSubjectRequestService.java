package com.awap.privacy.application;

import com.awap.common.api.AwapException;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Data subject request lifecycle (issue 651): create, verify and read.
 *
 * <p>A request must be verified by an actor other than the subject before the erasure service may
 * execute it. Every transition writes an immutable audit row; the audit value names the request
 * type only, never the subject's personal data.
 */
@Service
public class DataSubjectRequestService {

  static final String AUDIT_ENTITY_TYPE = "DATA_SUBJECT_REQUEST";
  static final String AUDIT_CREATED = "DATA_SUBJECT_REQUEST_CREATED";
  static final String AUDIT_VERIFIED = "DATA_SUBJECT_REQUEST_VERIFIED";

  private final DataSubjectRequestRepository repository;
  private final OrganizationAuditEventRepository auditRepository;
  private final Clock clock;

  @Autowired
  public DataSubjectRequestService(
      DataSubjectRequestRepository repository, OrganizationAuditEventRepository auditRepository) {
    this(repository, auditRepository, Clock.systemUTC());
  }

  public DataSubjectRequestService(
      DataSubjectRequestRepository repository,
      OrganizationAuditEventRepository auditRepository,
      Clock clock) {
    this.repository = repository;
    this.auditRepository = auditRepository;
    this.clock = clock;
  }

  /** Opens a request for a subject of the tenant. */
  @Transactional
  public DataSubjectRequest create(
      UUID targetTenantId,
      UUID callerTenantId,
      String callerRole,
      UUID actorId,
      UUID subjectId,
      DataSubjectRequestType type) {
    PrivacyAccess.requireTenantAdmin(callerRole);
    PrivacyAccess.requireTenantScope(targetTenantId, callerTenantId, callerRole);
    if (subjectId == null || type == null) {
      throw AwapException.validation("subjectId and type are required.");
    }
    if (!repository.subjectExists(targetTenantId, subjectId)) {
      throw AwapException.notFound("The data subject was not found in this tenant.");
    }
    Instant now = clock.instant();
    DataSubjectRequest request =
        new DataSubjectRequest(
            UUID.randomUUID(),
            targetTenantId,
            subjectId,
            type,
            DataSubjectRequestStatus.REQUESTED,
            actorId,
            now,
            null,
            null,
            null,
            null);
    repository.insert(request);
    record(targetTenantId, request.id(), AUDIT_CREATED, type.name(), actorId);
    return request;
  }

  /** Verifies a requested request; the subject can never verify its own request. */
  @Transactional
  public DataSubjectRequest verify(
      UUID targetTenantId,
      UUID callerTenantId,
      String callerRole,
      UUID verifierId,
      UUID requestId) {
    DataSubjectRequest request =
        loadAuthorised(targetTenantId, callerTenantId, callerRole, requestId);
    if (verifierId == null) {
      throw AwapException.validation("A verifier is required to verify a data subject request.");
    }
    if (request.status() != DataSubjectRequestStatus.REQUESTED) {
      throw AwapException.conflict("Only a requested data subject request can be verified.");
    }
    if (verifierId.equals(request.subjectId())) {
      throw AwapException.conflict("A data subject cannot verify their own request.");
    }
    Instant now = clock.instant();
    repository.markVerified(targetTenantId, requestId, verifierId, now);
    record(targetTenantId, requestId, AUDIT_VERIFIED, request.type().name(), verifierId);
    return new DataSubjectRequest(
        request.id(),
        request.tenantId(),
        request.subjectId(),
        request.type(),
        DataSubjectRequestStatus.VERIFIED,
        request.requestedBy(),
        request.requestedAt(),
        verifierId,
        now,
        null,
        null);
  }

  /** Reads a request for an authorised tenant admin. */
  @Transactional(readOnly = true)
  public DataSubjectRequest get(
      UUID targetTenantId, UUID callerTenantId, String callerRole, UUID requestId) {
    return loadAuthorised(targetTenantId, callerTenantId, callerRole, requestId);
  }

  /** Applies the role and tenant rules and loads the request, or fails with 403/404. */
  public DataSubjectRequest loadAuthorised(
      UUID targetTenantId, UUID callerTenantId, String callerRole, UUID requestId) {
    PrivacyAccess.requireTenantAdmin(callerRole);
    PrivacyAccess.requireTenantScope(targetTenantId, callerTenantId, callerRole);
    if (requestId == null) {
      throw AwapException.validation("requestId is required.");
    }
    return repository
        .findById(targetTenantId, requestId)
        .orElseThrow(() -> AwapException.notFound("The data subject request was not found."));
  }

  /** Writes an immutable audit row for a request transition (used by the erasure service too). */
  void record(UUID tenantId, UUID requestId, String action, String detail, UUID actorId) {
    auditRepository.save(
        new OrganizationAuditEvent(
            tenantId, AUDIT_ENTITY_TYPE, requestId, action, null, detail, actorId));
  }
}
