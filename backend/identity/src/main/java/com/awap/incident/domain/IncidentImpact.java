package com.awap.incident.domain;

/**
 * Impact criteria mapped to the documented severity baseline (issue 630).
 *
 * <p>Tenant-wide outage, data loss and security event default to Sev1; a degraded core workflow
 * defaults to Sev2; single-tenant inconvenience defaults to Sev3. When several criteria match, the
 * highest severity wins unless an explicit override with justification is supplied.
 */
public enum IncidentImpact {
  TENANT_WIDE_OUTAGE(IncidentSeverity.SEV1),
  DATA_LOSS(IncidentSeverity.SEV1),
  SECURITY_EVENT(IncidentSeverity.SEV1),
  DEGRADED_CORE_WORKFLOW(IncidentSeverity.SEV2),
  SINGLE_TENANT_INCONVENIENCE(IncidentSeverity.SEV3);

  private final IncidentSeverity defaultSeverity;

  IncidentImpact(IncidentSeverity defaultSeverity) {
    this.defaultSeverity = defaultSeverity;
  }

  public IncidentSeverity defaultSeverity() {
    return defaultSeverity;
  }
}
