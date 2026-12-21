package com.awap.notification.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.UserRepository;
import com.awap.notification.domain.NotificationChannel;
import com.awap.notification.domain.SlaContactPolicy;
import com.awap.notification.infrastructure.SlaContactPolicyRepository;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Tenant-scoped SLA contact policy (issue 628): configured contacts receive SLA warnings and
 * breaches, an empty list falls back to tenant admins at notification time. Recipient ids are
 * validated against the owning tenant and active users before they are stored.
 */
@Service
public class SlaContactPolicyService {

  static final String AUDIT_ENTITY_TYPE = "SLA_CONTACT_POLICY";
  static final String AUDIT_ACTION = "SLA_CONTACT_POLICY_UPDATED";

  private final SlaContactPolicyRepository repository;
  private final UserRepository userRepository;
  private final OrganizationAuditEventRepository auditRepository;
  private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;
  private final Clock clock;

  @Autowired
  public SlaContactPolicyService(
      SlaContactPolicyRepository repository,
      UserRepository userRepository,
      OrganizationAuditEventRepository auditRepository,
      com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
    this(repository, userRepository, auditRepository, objectMapper, Clock.systemUTC());
  }

  public SlaContactPolicyService(
      SlaContactPolicyRepository repository,
      UserRepository userRepository,
      OrganizationAuditEventRepository auditRepository,
      com.fasterxml.jackson.databind.ObjectMapper objectMapper,
      Clock clock) {
    this.repository = repository;
    this.userRepository = userRepository;
    this.auditRepository = auditRepository;
    this.objectMapper = objectMapper;
    this.clock = clock;
  }

  /** Returns the stored policy or the default (empty contacts, default channel). */
  @Transactional(readOnly = true)
  public SlaContactPolicy get(UUID tenantId) {
    return repository
        .findByTenantId(tenantId)
        .orElse(new SlaContactPolicy(tenantId, List.of(), null, null, null));
  }

  /** Validates and stores the tenant policy, recording an audit event. */
  @Transactional
  public SlaContactPolicy update(
      UUID tenantId, UUID actorId, List<UUID> recipientUserIds, String channel) {
    List<UUID> ids =
        recipientUserIds == null
            ? List.of()
            : recipientUserIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
    for (UUID userId : ids) {
      boolean valid =
          userRepository
              .findByIdAndTenantId(userId, tenantId)
              .filter(user -> !user.isDeleted())
              .filter(user -> user.getEmail() != null && !user.getEmail().isBlank())
              .isPresent();
      if (!valid) {
        throw new AwapException(
            ErrorCode.VALIDATION_FAILED,
            HttpStatus.BAD_REQUEST,
            "Unknown or deleted user: " + userId);
      }
    }
    NotificationChannel parsed = parseChannel(channel);
    SlaContactPolicy policy = new SlaContactPolicy(tenantId, ids, parsed, actorId, clock.instant());
    repository.upsert(policy);
    auditRepository.save(
        new OrganizationAuditEvent(
            tenantId, AUDIT_ENTITY_TYPE, tenantId, AUDIT_ACTION, null, describe(policy), actorId));
    return policy;
  }

  private NotificationChannel parseChannel(String channel) {
    if (channel == null || channel.isBlank()) {
      return null;
    }
    try {
      return NotificationChannel.valueOf(channel.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "channel is not supported: " + channel);
    }
  }

  private String describe(SlaContactPolicy policy) {
    Map<String, Object> detail = new LinkedHashMap<>();
    detail.put("recipientCount", policy.recipientUserIds().size());
    detail.put("channel", policy.channel() == null ? null : policy.channel().name());
    try {
      return objectMapper.writeValueAsString(detail);
    } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
      return "{}";
    }
  }
}
