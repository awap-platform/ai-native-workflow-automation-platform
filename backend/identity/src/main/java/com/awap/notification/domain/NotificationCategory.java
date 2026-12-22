package com.awap.notification.domain;

import com.awap.common.api.AwapException;
import java.util.Locale;
import java.util.Set;

/** Event category used to resolve notification channel preferences. */
public enum NotificationCategory {
  SECURITY(true),
  SLA(false),
  TASK(false),
  WORKFLOW(false),
  SYSTEM(false);

  private final boolean mandatory;

  NotificationCategory(boolean mandatory) {
    this.mandatory = mandatory;
  }

  /** Mandatory categories cannot be disabled; security notifications are never dropped. */
  public boolean mandatory() {
    return mandatory;
  }

  public static NotificationCategory parse(String raw) {
    if (raw == null || raw.isBlank()) {
      throw AwapException.validation("category is required.");
    }
    try {
      return valueOf(raw.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException ex) {
      throw AwapException.validation(
          "category must be one of SECURITY, SLA, TASK, WORKFLOW or SYSTEM.");
    }
  }

  private static final Set<String> SECURITY_EVENTS =
      Set.of(
          "SECURITY_ALERT",
          "SUSPICIOUS_LOGIN",
          "LOGIN_ALERT",
          "PASSWORD_CHANGED",
          "ACCOUNT_LOCKED");

  /** Maps a lifecycle event type (or template key fallback) to its preference category. */
  public static NotificationCategory fromEventType(String eventType) {
    String value = eventType == null ? "" : eventType.trim().toUpperCase(Locale.ROOT);
    if (SECURITY_EVENTS.contains(value) || value.contains("SECURITY")) {
      return SECURITY;
    }
    if (value.startsWith("SLA")) {
      return SLA;
    }
    if (value.startsWith("TASK")) {
      return TASK;
    }
    if (value.startsWith("WORKFLOW")) {
      return WORKFLOW;
    }
    if (value.contains("TENANT_SIGNUP") || value.contains("SIGNUP")) {
      return SECURITY;
    }
    return SYSTEM;
  }
}
