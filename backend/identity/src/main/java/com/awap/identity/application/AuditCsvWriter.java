package com.awap.identity.application;

import com.awap.organization.domain.OrganizationAuditEvent;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Renders an audit window as CSV (issue #534).
 *
 * <p>Both exporters share this writer so the tenant file and the platform file have the same
 * columns, the same escaping and the same line ending. The platform export is entirely {@code
 * PLATFORM} rows, so repeating a {@code scope} column would add noise rather than information.
 */
final class AuditCsvWriter {

  static final String HEADER = "createdAt,entityType,entityId,action,oldValue,newValue,actorId\n";

  private AuditCsvWriter() {}

  static byte[] toCsv(List<OrganizationAuditEvent> rows) {
    StringBuilder csv = new StringBuilder(HEADER);
    for (OrganizationAuditEvent event : rows) {
      csv.append(value(event.getCreatedAt()))
          .append(',')
          .append(value(event.getEntityType()))
          .append(',')
          .append(value(event.getEntityId()))
          .append(',')
          .append(value(event.getAction()))
          .append(',')
          .append(value(event.getOldValue()))
          .append(',')
          .append(value(event.getNewValue()))
          .append(',')
          .append(value(event.getActorId()))
          .append('\n');
    }
    return csv.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static String value(Object value) {
    if (value == null) {
      return "";
    }
    String text = value.toString();
    if (text.contains(",") || text.contains("\"") || text.contains("\n") || text.contains("\r")) {
      return '"' + text.replace("\"", "\"\"") + '"';
    }
    return text;
  }
}
