package com.awap.tenancy.application;

import com.awap.common.api.AwapException;
import com.awap.identity.domain.TenantDeletionState;
import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;
import com.awap.tenancy.domain.TenantDeletionStatus;
import com.awap.tenancy.infrastructure.TenantDeletionEvidenceRepository;
import com.awap.tenancy.infrastructure.TenantDeletionRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Platform-admin side of tenant deletion (issue 652).
 *
 * <p>Only a {@code SYSTEM_ADMIN} may request or confirm a deletion. The request flip the tenant to
 * {@code PENDING_DELETION} at once (the login path refuses the tenant from then on), returns a
 * one-time confirmation token whose digest is stored, and opens a cooling-off window. Confirmation
 * requires the matching token and the elapsed window, then runs the purge worker inline.
 */
@Service
public class TenantDeletionService {

  private final TenantDeletionRepository repository;
  private final TenantDeletionEvidenceRepository evidence;
  private final TenantPurgeWorker worker;
  private final Clock clock;
  private final long coolingOffHours;

  @Autowired
  public TenantDeletionService(
      TenantDeletionRepository repository,
      TenantDeletionEvidenceRepository evidence,
      TenantPurgeWorker worker,
      @Value("${awap.privacy.tenant-deletion.cooling-off-hours:24}") long coolingOffHours) {
    this(repository, evidence, worker, Clock.systemUTC(), coolingOffHours);
  }

  public TenantDeletionService(
      TenantDeletionRepository repository,
      TenantDeletionEvidenceRepository evidence,
      TenantPurgeWorker worker,
      Clock clock,
      long coolingOffHours) {
    this.repository = repository;
    this.evidence = evidence;
    this.worker = worker;
    this.clock = clock;
    this.coolingOffHours = Math.max(1L, coolingOffHours);
  }

  /** Opens a deletion request and returns the confirmation token once. */
  @Transactional
  public DeletionRequestCreated requestDeletion(String callerRole, UUID actorId, UUID tenantId) {
    PlatformAccess.requirePlatformAdmin(callerRole);
    TenantDeletionState state =
        repository
            .findState(tenantId)
            .orElseThrow(() -> AwapException.notFound("The tenant was not found."));
    if (state != TenantDeletionState.ACTIVE) {
      throw AwapException.conflict("The tenant is already pending deletion or deleted.");
    }
    Instant now = clock.instant();
    Instant executeAfter = now.plus(Duration.ofHours(coolingOffHours));
    String token = UUID.randomUUID() + "-" + UUID.randomUUID();
    TenantDeletionRequest request =
        new TenantDeletionRequest(
            UUID.randomUUID(),
            tenantId,
            actorId,
            now,
            executeAfter,
            TenantDeletionStatus.PENDING,
            null,
            null);
    repository.insertRequest(request, digest(token), executeAfter);
    repository.markTenantPendingDeletion(tenantId, now, executeAfter);
    return new DeletionRequestCreated(request, token);
  }

  /** Confirms a request with its token after the cooling-off window and runs the purge. */
  @Transactional
  public TenantPurgeOutcome confirmDeletion(
      String callerRole, UUID tenantId, String confirmationToken) {
    PlatformAccess.requirePlatformAdmin(callerRole);
    if (repository.findState(tenantId).isEmpty()) {
      throw AwapException.notFound("The tenant was not found.");
    }
    if (confirmationToken == null || confirmationToken.isBlank()) {
      throw AwapException.validation("A confirmation token is required.");
    }
    TenantDeletionRequest request =
        repository
            .findLatestRequest(tenantId)
            .orElseThrow(
                () -> AwapException.notFound("No tenant deletion request exists for this tenant."));
    if (request.status() == TenantDeletionStatus.COMPLETED) {
      TenantDeletionEvidence existing =
          evidence
              .findByRequestId(request.id())
              .orElseThrow(
                  () -> AwapException.notFound("The tenant deletion evidence was not found."));
      return new TenantPurgeOutcome(request, existing);
    }
    String stored = repository.findTokenDigest(request.id()).orElse("");
    if (!stored.equals(digest(confirmationToken))) {
      throw AwapException.validation("The confirmation token does not match.");
    }
    if (clock.instant().isBefore(request.executeAfter())) {
      throw AwapException.conflict("The cooling-off window has not elapsed.");
    }
    if (request.status() == TenantDeletionStatus.PENDING) {
      repository.markReady(request.id());
    }
    return worker.purge(request.id());
  }

  /** Current deletion state, latest request and evidence of a tenant. */
  @Transactional(readOnly = true)
  public TenantDeletionStatusView status(String callerRole, UUID tenantId) {
    PlatformAccess.requirePlatformAdmin(callerRole);
    TenantDeletionState state =
        repository
            .findState(tenantId)
            .orElseThrow(() -> AwapException.notFound("The tenant was not found."));
    TenantDeletionRequest request = repository.findLatestRequest(tenantId).orElse(null);
    TenantDeletionEvidence row =
        request == null ? null : evidence.findByRequestId(request.id()).orElse(null);
    return new TenantDeletionStatusView(tenantId, state, request, row);
  }

  /** One-way digest of the confirmation token; the raw token is never stored. */
  public static String digest(String token) {
    return UUID.nameUUIDFromBytes(token.getBytes(StandardCharsets.UTF_8)).toString();
  }

  public record DeletionRequestCreated(TenantDeletionRequest request, String confirmationToken) {}

  public record TenantDeletionStatusView(
      UUID tenantId,
      TenantDeletionState state,
      TenantDeletionRequest request,
      TenantDeletionEvidence evidence) {}
}
