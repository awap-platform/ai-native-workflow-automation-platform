package com.awap.privacy.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The immutable erasure evidence row: what was erased, how many rows per table, when and by whom.
 *
 * <p>The subject reference is opaque (a SHA-256 prefix of tenant and subject id), so the evidence
 * proves the erasure without retaining the erased personal data or a directly re-usable identifier.
 *
 * @param id evidence id
 * @param requestId the completed request
 * @param tenantId owning tenant
 * @param subjectReference opaque subject reference
 * @param erasedAt when the erasure completed
 * @param actorId the actor that executed the erasure
 * @param tableCounts rows affected per erasure step
 * @param totalRows sum of the per-step counts
 */
public record ErasureEvidence(
    UUID id,
    UUID requestId,
    UUID tenantId,
    String subjectReference,
    Instant erasedAt,
    UUID actorId,
    Map<String, Integer> tableCounts,
    int totalRows) {}
