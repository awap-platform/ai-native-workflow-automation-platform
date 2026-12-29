package com.awap.retention.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import com.awap.retention.domain.RetentionDataClass;
import com.awap.retention.domain.RetentionDryRun;
import com.awap.retention.domain.RetentionPolicy;
import com.awap.retention.domain.TenantRetentionPolicy;
import com.awap.retention.infrastructure.RetentionPolicyRepository;
import com.awap.retention.infrastructure.RetentionPurgeRepository;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant-configurable retention policy service (issue 654).
 *
 * <p>Reads merge the stored overrides with the per-class defaults; updates validate the bounds,
 * upsert the override and write an immutable audit row with the old and new window. The dry-run
 * uses the same eligibility predicate as the purge helpers, so its counts match what a scheduled
 * pass would delete for a fixed clock.
 */
@Service
public class RetentionPolicyService {

  static final String AUDIT_ENTITY_TYPE = "RETENTION_POLICY";
  static final String AUDIT_UPDATED = "RETENTION_POLICY_UPDATED";
  private static final Set<String> ADMIN_ROLES = Set.of("TENANT_ADMIN", "SYSTEM_ADMIN");

  private final RetentionPolicyRepository policies;
  private final RetentionPurgeRepository purgeRepository;
  private final OrganizationAuditEventRepository auditRepository;
  private final Clock clock;

  @Autowired
  public RetentionPolicyService(
      RetentionPolicyRepository policies,
      RetentionPurgeRepository purgeRepository,
      OrganizationAuditEventRepository auditRepository) {
    this(policies, purgeRepository, auditRepository, Clock.systemUTC());
  }

  public RetentionPolicyService(
      RetentionPolicyRepository policies,
      RetentionPurgeRepository purgeRepository,
      OrganizationAuditEventRepository auditRepository,
      Clock clock) {
    this.policies = policies;
    this.purgeRepository = purgeRepository;
    this.auditRepository = auditRepository;
    this.clock = clock;
  }

  /** Effective policies for a tenant without an authorization check, for the scheduler. */
  public Map<RetentionDataClass, RetentionPolicy> effectivePolicies(UUID tenantId) {
    Map<RetentionDataClass, Integer> overrides = policies.findOverrides(tenantId);
    Map<RetentionDataClass, RetentionPolicy> effective = new EnumMap<>(RetentionDataClass.class);
    for (RetentionDataClass dataClass : RetentionDataClass.values()) {
      int days = overrides.getOrDefault(dataClass, dataClass.defaultRetentionDays());
      effective.put(dataClass, new RetentionPolicy(dataClass, days));
    }
    return effective;
  }

  /** Lists the effective policies for an authorized tenant admin. */
  @Transactional(readOnly = true)
  public List<RetentionPolicy> list(UUID targetTenantId, UUID callerTenantId, String role) {
    authorize(targetTenantId, callerTenantId, role);
    Map<RetentionDataClass, Integer> overrides = new EnumMap<>(RetentionDataClass.class);
    for (TenantRetentionPolicy stored : policies.findByTenant(targetTenantId)) {
      overrides.put(stored.dataClass(), stored.retentionDays());
    }
    List<RetentionPolicy> result = new ArrayList<>();
    for (RetentionDataClass dataClass : RetentionDataClass.values()) {
      int days = overrides.getOrDefault(dataClass, dataClass.defaultRetentionDays());
      result.add(new RetentionPolicy(dataClass, days));
    }
    return result;
  }

  /** Stores an override for one class and records the old and new window in the audit trail. */
  @Transactional
  public RetentionPolicy update(
      UUID targetTenantId,
      UUID callerTenantId,
      String role,
      UUID actorId,
      RetentionDataClass dataClass,
      Integer retentionDays) {
    authorize(targetTenantId, callerTenantId, role);
    if (dataClass == null || retentionDays == null) {
      throw AwapException.validation("dataClass and retentionDays are required.");
    }
    RetentionPolicy updated;
    try {
      updated = new RetentionPolicy(dataClass, retentionDays);
    } catch (IllegalArgumentException invalid) {
      throw AwapException.validation(invalid.getMessage());
    }
    int previous =
        policies
            .find(targetTenantId, dataClass)
            .map(TenantRetentionPolicy::retentionDays)
            .orElse(dataClass.defaultRetentionDays());
    policies.upsert(
        new TenantRetentionPolicy(
            targetTenantId, dataClass, retentionDays, actorId, clock.instant()));
    auditRepository.save(
        new OrganizationAuditEvent(
            targetTenantId,
            AUDIT_ENTITY_TYPE,
            entityId(dataClass),
            AUDIT_UPDATED,
            String.valueOf(previous),
            String.valueOf(retentionDays),
            actorId));
    return updated;
  }

  /** Counts rows each class would purge right now for an authorized tenant admin. */
  @Transactional(readOnly = true)
  public RetentionDryRun dryRun(UUID targetTenantId, UUID callerTenantId, String role) {
    authorize(targetTenantId, callerTenantId, role);
    Instant now = clock.instant();
    Map<RetentionDataClass, RetentionPolicy> effective = effectivePolicies(targetTenantId);
    List<RetentionDryRun.ClassPreview> previews = new ArrayList<>();
    for (RetentionPolicy policy : effective.values()) {
      Instant cutoff = policy.cutoff(now);
      int count = purgeRepository.countEligible(policy.dataClass(), targetTenantId, cutoff);
      previews.add(
          new RetentionDryRun.ClassPreview(
              policy.dataClass(),
              policy.retentionDays(),
              policy.dataClass().defaultRetentionDays(),
              cutoff,
              count));
    }
    return new RetentionDryRun(targetTenantId, now, previews);
  }

  private static void authorize(UUID targetTenantId, UUID callerTenantId, String role) {
    if (role == null || !ADMIN_ROLES.contains(role)) {
      throw new AwapException(
          ErrorCode.FORBIDDEN,
          HttpStatus.FORBIDDEN,
          "Only tenant admins can manage retention policies.");
    }
    if (!"SYSTEM_ADMIN".equals(role)
        && (targetTenantId == null || !Objects.equals(targetTenantId, callerTenantId))) {
      throw new AwapException(ErrorCode.FORBIDDEN, HttpStatus.FORBIDDEN, "Access denied.");
    }
  }

  private static UUID entityId(RetentionDataClass dataClass) {
    return UUID.nameUUIDFromBytes(
        ("retention:" + dataClass.name()).getBytes(StandardCharsets.UTF_8));
  }
}
