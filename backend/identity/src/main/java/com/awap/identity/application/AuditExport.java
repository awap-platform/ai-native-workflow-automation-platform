package com.awap.identity.application;

import java.util.Arrays;

/** CSV bytes plus whether the row limit truncated the audit window (issue #534). */
public record AuditExport(byte[] body, boolean truncated) {

  @Override
  public boolean equals(Object other) {
    if (this == other) {
      return true;
    }
    if (!(other instanceof AuditExport export)) {
      return false;
    }
    return truncated == export.truncated && Arrays.equals(body, export.body);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(body) + Boolean.hashCode(truncated);
  }

  @Override
  public String toString() {
    return "AuditExport[body=" + body.length + " bytes, truncated=" + truncated + "]";
  }
}
