package com.awap.engine.domain;

import java.time.Instant;
import java.util.UUID;

/** One execution-log row selected for retention archiving before deletion (issue 653). */
public record ExecutionLogRecord(
    UUID id,
    UUID tenantId,
    UUID workflowInstanceId,
    String nodeId,
    String nodeType,
    String action,
    String payload,
    Instant createdAt) {}
