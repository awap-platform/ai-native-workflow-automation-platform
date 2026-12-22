package com.awap.incident.domain;

import com.awap.common.api.AwapException;

/** Incident lifecycle statuses and the allowed transition graph (issue 630). */
public enum IncidentStatus {
  OPEN,
  ACKNOWLEDGED,
  RESOLVED,
  CLOSED;

  /** Returns whether a transition from this status to {@code next} is allowed. */
  public boolean canTransitionTo(IncidentStatus next) {
    if (next == null) {
      return false;
    }
    return switch (this) {
      case OPEN -> next == ACKNOWLEDGED || next == RESOLVED;
      case ACKNOWLEDGED -> next == RESOLVED;
      case RESOLVED -> next == CLOSED;
      case CLOSED -> false;
    };
  }

  /** Rejects an invalid transition with a 409 conflict. */
  public void requireTransitionTo(IncidentStatus next) {
    if (!canTransitionTo(next)) {
      throw AwapException.conflict(
          "Incident transition " + this + " -> " + next + " is not allowed.");
    }
  }

  public boolean isTerminal() {
    return this == RESOLVED || this == CLOSED;
  }
}
