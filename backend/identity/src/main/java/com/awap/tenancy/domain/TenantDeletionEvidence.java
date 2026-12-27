package com.awap.tenancy.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The immutable tenant deletion evidence row: rows deleted per table step, objects deleted per
 * store, when and by whom. It carries counts only, never tenant data.
 *
 * @param id evidence id
 * @param requestId the completed request
 * @param tenantId the deleted tenant
 * @param deletedAt when the purge completed
 * @param actorId the platform admin that requested the deletion
 * @param tableCounts rows deleted per purge step
 * @param objectCounts objects deleted per object store step
 * @param totalRows sum of the table counts
 * @param totalObjects sum of the object counts
 */
public record TenantDeletionEvidence(
    UUID id,
    UUID requestId,
    UUID tenantId,
    Instant deletedAt,
    UUID actorId,
    Map<String, Integer> tableCounts,
    Map<String, Integer> objectCounts,
    int totalRows,
    int totalObjects) {}
