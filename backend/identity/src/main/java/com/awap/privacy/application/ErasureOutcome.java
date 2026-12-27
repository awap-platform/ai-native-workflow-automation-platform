package com.awap.privacy.application;

import com.awap.privacy.domain.DataSubjectRequest;
import com.awap.privacy.domain.ErasureEvidence;

/**
 * Result of an erasure execution (issue 651): the request in its resulting state and, when the run
 * completed, the immutable evidence row. The evidence is null while the request is incomplete.
 *
 * @param request the request after the run
 * @param evidence the evidence row, or null when the run is not complete
 */
public record ErasureOutcome(DataSubjectRequest request, ErasureEvidence evidence) {}
