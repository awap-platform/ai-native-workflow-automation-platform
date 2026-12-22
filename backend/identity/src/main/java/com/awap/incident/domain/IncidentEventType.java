package com.awap.incident.domain;

/** Append-only incident timeline event types (issue 630). */
public enum IncidentEventType {
  OPENED,
  UPDATED,
  OVERRIDE,
  ACKNOWLEDGED,
  RESOLVED,
  CLOSED,
  NOTE,
  RESPONSE_WARNING,
  RESPONSE_BREACH,
  RESOLUTION_WARNING,
  RESOLUTION_BREACH
}
