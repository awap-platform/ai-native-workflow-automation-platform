package com.awap.analytics.domain;

import java.time.Instant;
import java.util.UUID;

/**
 * One recorded task or process SLA breach (issue 627).
 *
 * @param breachKey durable per-deadline identity: {@code <scope>:<subjectId>:<deadlineEpochMillis>}
 * @param scope {@code TASK} or {@code PROCESS}
 * @param subjectId the task id for task breaches, the workflow instance id for process breaches
 * @param source the SLA source (APPROVAL, TASK, MANUAL, PROCESS or UNKNOWN)
 * @param severity derived from how late the breach was detected at (LOW, MEDIUM, HIGH, CRITICAL)
 * @param targetSeconds the SLA target in seconds when known, else {@code null}
 */
public record SlaBreachRecord(
    UUID id,
    UUID tenantId,
    String breachKey,
    String scope,
    UUID subjectId,
    UUID taskId,
    UUID workflowInstanceId,
    String source,
    String severity,
    Long targetSeconds,
    Instant deadlineAt,
    Instant detectedAt,
    long overdueMs) {}
