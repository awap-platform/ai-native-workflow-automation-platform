package com.awap.privacy.application;

import com.awap.common.api.AwapException;
import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.DataSubjectRequestStatus;
import com.awap.privacy.domain.DataSubjectRequestType;
import com.awap.privacy.domain.ErasureEvidence;
import com.awap.privacy.infrastructure.DataSubjectRequestRepository;
import com.awap.privacy.infrastructure.ErasureEvidenceRepository;
import com.awap.privacy.infrastructure.ErasureStepRepository;
import com.awap.privacy.infrastructure.SubjectErasureRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Executes a verified erasure request (issue 651).
 *
 * <p>The run is idempotent and resumable: every finished step is recorded, a repeated execution
 * returns the existing evidence without touching a table again, and a failure records the failing
 * step and resumes from the next unfinished step, so no row is counted twice. Kept rows (task
 * comments, copilot sessions, audit events) are anonymised; personal rows (user, tokens, SSO
 * identities, copilot turns) are deleted.
 */
@Service
public class ErasureService {

  static final String AUDIT_COMPLETED = "DATA_SUBJECT_ERASURE_COMPLETED";
  static final String AUDIT_PARTIAL = "DATA_SUBJECT_ERASURE_PARTIAL";

  /**
   * Sentinel author for anonymised rows: keeps the NOT NULL columns while dropping the identity.
   */
  public static final UUID ANONYMISED_ACTOR =
      UUID.fromString("00000000-0000-0000-0000-00000000e2a5");

  private static final int MAX_FAILURE_REASON = 500;

  private final DataSubjectRequestService requests;
  private final DataSubjectRequestRepository requestRepository;
  private final ErasureStepRepository stepRepository;
  private final ErasureEvidenceRepository evidenceRepository;
  private final SubjectErasureRepository subjectRepository;
  private final SubjectErasureSideEffects sideEffects;
  private final Clock clock;

  @Autowired
  public ErasureService(
      DataSubjectRequestService requests,
      DataSubjectRequestRepository requestRepository,
      ErasureStepRepository stepRepository,
      ErasureEvidenceRepository evidenceRepository,
      SubjectErasureRepository subjectRepository,
      SubjectErasureSideEffects sideEffects) {
    this(
        requests,
        requestRepository,
        stepRepository,
        evidenceRepository,
        subjectRepository,
        sideEffects,
        Clock.systemUTC());
  }

  public ErasureService(
      DataSubjectRequestService requests,
      DataSubjectRequestRepository requestRepository,
      ErasureStepRepository stepRepository,
      ErasureEvidenceRepository evidenceRepository,
      SubjectErasureRepository subjectRepository,
      SubjectErasureSideEffects sideEffects,
      Clock clock) {
    this.requests = requests;
    this.requestRepository = requestRepository;
    this.stepRepository = stepRepository;
    this.evidenceRepository = evidenceRepository;
    this.subjectRepository = subjectRepository;
    this.sideEffects = sideEffects;
    this.clock = clock;
  }

  /**
   * Runs (or resumes) the erasure for a verified request. A completed request answers with its
   * existing evidence; a step failure leaves the request in {@code PARTIAL_FAILURE}, names the step
   * and returns without evidence so the caller can retry.
   */
  @Transactional
  public ErasureOutcome execute(
      UUID targetTenantId, UUID callerTenantId, String callerRole, UUID actorId, UUID requestId) {
    DataSubjectRequest request =
        requests.loadAuthorised(targetTenantId, callerTenantId, callerRole, requestId);
    if (request.type() != DataSubjectRequestType.ERASURE) {
      throw AwapException.validation("Only erasure requests can be executed.");
    }
    if (request.status() == DataSubjectRequestStatus.COMPLETED) {
      ErasureEvidence existing =
          evidenceRepository
              .findByRequestId(targetTenantId, requestId)
              .orElseThrow(() -> AwapException.notFound("The erasure evidence was not found."));
      return new ErasureOutcome(request, existing);
    }
    if (request.status() == DataSubjectRequestStatus.REQUESTED || !request.verified()) {
      throw AwapException.conflict("A data subject request must be verified before execution.");
    }

    Map<String, Integer> counts =
        new LinkedHashMap<>(stepRepository.completedSteps(targetTenantId, requestId));
    requestRepository.markInProgress(targetTenantId, requestId);
    for (ErasureStep step : ErasureStep.values()) {
      if (counts.containsKey(step.name())) {
        continue;
      }
      int rows;
      try {
        rows = run(step, targetTenantId, request.subjectId(), requestId);
      } catch (RuntimeException failure) {
        String reason = failureReason(step, failure);
        requestRepository.markPartialFailure(targetTenantId, requestId, reason);
        requests.record(targetTenantId, requestId, AUDIT_PARTIAL, reason, actorId);
        return new ErasureOutcome(
            withStatus(request, DataSubjectRequestStatus.PARTIAL_FAILURE, null, reason), null);
      }
      stepRepository.record(targetTenantId, requestId, step.name(), rows, clock.instant());
      counts.put(step.name(), rows);
    }

    Instant now = clock.instant();
    ErasureEvidence evidence =
        new ErasureEvidence(
            UUID.randomUUID(),
            requestId,
            targetTenantId,
            subjectReference(targetTenantId, request.subjectId()),
            now,
            actorId,
            counts,
            total(counts));
    evidenceRepository.insert(evidence);
    requestRepository.markCompleted(targetTenantId, requestId, now);
    requests.record(
        targetTenantId,
        requestId,
        AUDIT_COMPLETED,
        "steps=" + counts.size() + ",rows=" + evidence.totalRows(),
        actorId);
    return new ErasureOutcome(
        withStatus(request, DataSubjectRequestStatus.COMPLETED, now, null), evidence);
  }

  private int run(ErasureStep step, UUID tenantId, UUID subjectId, UUID requestId) {
    return switch (step) {
      case NOTIFICATIONS_ANONYMISED ->
          subjectRepository.anonymiseNotifications(tenantId, subjectId, "erased:" + requestId);
      case REFRESH_TOKENS_DELETED -> subjectRepository.deleteRefreshTokens(tenantId, subjectId);
      case SSO_IDENTITIES_DELETED -> subjectRepository.deleteSsoIdentities(tenantId, subjectId);
      case TASK_COMMENTS_ANONYMISED ->
          subjectRepository.anonymiseTaskComments(tenantId, subjectId, ANONYMISED_ACTOR);
      case COPILOT_TURNS_DELETED -> subjectRepository.deleteCopilotTurns(tenantId, subjectId);
      case COPILOT_SESSIONS_ANONYMISED ->
          subjectRepository.anonymiseCopilotSessions(tenantId, subjectId, ANONYMISED_ACTOR);
      case USER_DELETED -> subjectRepository.deleteUser(tenantId, subjectId);
      case AUDIT_ROWS_REDACTED -> subjectRepository.redactAuditEvents(tenantId, subjectId);
      case CACHES_EVICTED -> sideEffects.evictCaches(tenantId, subjectId);
      case INDEX_ENTRIES_DELETED -> sideEffects.deleteIndexEntries(tenantId, subjectId);
    };
  }

  private static String failureReason(ErasureStep step, RuntimeException failure) {
    String reason = step.name() + ": " + failure.getMessage();
    return reason.substring(0, Math.min(reason.length(), MAX_FAILURE_REASON));
  }

  /**
   * Opaque subject reference for the evidence row: a name-based UUID derived from tenant and
   * subject id, so the evidence proves the erasure without storing a directly re-usable identifier.
   */
  private static String subjectReference(UUID tenantId, UUID subjectId) {
    return UUID.nameUUIDFromBytes((tenantId + ":" + subjectId).getBytes(StandardCharsets.UTF_8))
        .toString();
  }

  private static int total(Map<String, Integer> counts) {
    return counts.values().stream().mapToInt(Integer::intValue).sum();
  }

  private static DataSubjectRequest withStatus(
      DataSubjectRequest request,
      DataSubjectRequestStatus status,
      Instant completedAt,
      String failureReason) {
    return new DataSubjectRequest(
        request.id(),
        request.tenantId(),
        request.subjectId(),
        request.type(),
        status,
        request.requestedBy(),
        request.requestedAt(),
        request.verifiedBy(),
        request.verifiedAt(),
        completedAt,
        failureReason);
  }
}
