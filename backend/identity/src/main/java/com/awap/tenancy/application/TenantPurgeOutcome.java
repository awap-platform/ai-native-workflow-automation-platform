package com.awap.tenancy.application;

import com.awap.tenancy.domain.TenantDeletionEvidence;
import com.awap.tenancy.domain.TenantDeletionRequest;

/**
 * Result of a purge run: the request in its resulting state and, when complete, the evidence row.
 *
 * @param request the request after the run
 * @param evidence the evidence row, or null when the purge is not complete
 */
public record TenantPurgeOutcome(TenantDeletionRequest request, TenantDeletionEvidence evidence) {}
