package com.awap.identity.application;

import com.awap.common.api.AwapException;
import com.awap.common.api.ErrorCode;
import com.awap.identity.infrastructure.security.AdminScopeSession;
import com.awap.identity.interfaces.dto.AdminAuditPageResponse;
import com.awap.organization.domain.AuditScope;
import com.awap.organization.domain.OrganizationAuditEvent;
import com.awap.organization.infrastructure.OrganizationAuditEventRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads the platform half of the audit trail (issue #534).
 *
 * <p>Those rows are signup rejections that happen before a tenant exists. They are invisible to a
 * tenant session by policy, so this reader assumes the {@code awap_admin} role for the duration of
 * its transaction (see {@link AdminScopeSession}) and asks the repository for {@code PLATFORM} rows
 * only. Paging, the cursor format, the row caps and the CSV layout are shared with the tenant trail
 * ({@link AuditCursor}, {@link AuditCsvWriter}), so the two views cannot drift.
 *
 * <p>The caller's role is checked here as well as at the database: the console decides who may ask,
 * the database decides what exists to be seen.
 */
@Service
public class PlatformAuditReader {

  private final OrganizationAuditEventRepository repository;
  private final AdminScopeSession adminScopeSession;

  public PlatformAuditReader(
      OrganizationAuditEventRepository repository, AdminScopeSession adminScopeSession) {
    this.repository = repository;
    this.adminScopeSession = adminScopeSession;
  }

  /** One keyset page of the platform trail, newest first. */
  @Transactional(readOnly = true)
  public AdminAuditPageResponse page(String callerRole, String cursor, int limit) {
    AuditConsoleAccess.requireAdmin(callerRole);
    requirePageSize(limit);
    Pageable pageable = PageRequest.of(0, limit + 1);
    AuditCursor position = cursor == null || cursor.isBlank() ? null : AuditCursor.decode(cursor);
    List<OrganizationAuditEvent> rows =
        adminScopeSession.asAdmin(
            () ->
                position == null
                    ? repository.firstPageByScope(AuditScope.PLATFORM, pageable)
                    : repository.pageBeforeByScope(
                        AuditScope.PLATFORM, position.createdAt(), position.id(), pageable));
    boolean hasMore = rows.size() > limit;
    List<OrganizationAuditEvent> page = hasMore ? rows.subList(0, limit) : rows;
    String nextCursor =
        hasMore && !page.isEmpty()
            ? AuditCursor.encode(
                page.get(page.size() - 1).getCreatedAt(), page.get(page.size() - 1).getId())
            : null;
    return new AdminAuditPageResponse(
        page.stream().map(PlatformAuditReader::entry).toList(), nextCursor, hasMore);
  }

  /** Bounded CSV export of the platform window; the defaults match the tenant export. */
  @Transactional(readOnly = true)
  public AuditExport export(String callerRole, LocalDate from, LocalDate to) {
    AuditConsoleAccess.requireAdmin(callerRole);
    LocalDate end = to == null ? LocalDate.now(ZoneOffset.UTC) : to;
    LocalDate start = from == null ? end.minusDays(6) : from;
    if (start.isAfter(end)) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED, HttpStatus.BAD_REQUEST, "from must not be after to.");
    }
    Instant fromInclusive = start.atStartOfDay(ZoneOffset.UTC).toInstant();
    Instant toExclusive = end.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    List<OrganizationAuditEvent> rows =
        adminScopeSession.asAdmin(
            () ->
                repository.exportWindowByScope(
                    AuditScope.PLATFORM,
                    fromInclusive,
                    toExclusive,
                    PageRequest.of(0, AdminConsoleService.MAX_EXPORT_ROWS + 1)));
    boolean truncated = rows.size() > AdminConsoleService.MAX_EXPORT_ROWS;
    if (truncated) {
      rows = rows.subList(0, AdminConsoleService.MAX_EXPORT_ROWS);
    }
    return new AuditExport(AuditCsvWriter.toCsv(rows), truncated);
  }

  /** Projection shared with the tenant page so both trails expose the same fields. */
  static AdminAuditPageResponse.AuditEntry entry(OrganizationAuditEvent event) {
    return new AdminAuditPageResponse.AuditEntry(
        event.getId(),
        event.getScope(),
        event.getEntityType(),
        event.getEntityId(),
        event.getAction(),
        event.getOldValue(),
        event.getNewValue(),
        event.getActorId(),
        event.getCreatedAt());
  }

  private static void requirePageSize(int limit) {
    if (limit < 1 || limit > AdminConsoleService.MAX_AUDIT_PAGE_SIZE) {
      throw new AwapException(
          ErrorCode.VALIDATION_FAILED,
          HttpStatus.BAD_REQUEST,
          "limit must be between 1 and " + AdminConsoleService.MAX_AUDIT_PAGE_SIZE + ".");
    }
  }
}
