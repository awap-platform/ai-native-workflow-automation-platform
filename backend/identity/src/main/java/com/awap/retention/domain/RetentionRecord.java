package com.awap.retention.domain;

import java.time.Instant;
import java.util.UUID;

/** One claimed workflow data row archived before deletion (issue 654). */
public record RetentionRecord(UUID id, String rowJson, Instant eligibleAt) {}
