package com.awap.organization.infrastructure;

import com.awap.organization.domain.AuditScope;
import com.awap.organization.domain.OrganizationAuditEvent;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * Data access for the immutable organization audit trail.
 *
 * <p>Every read that spans the platform half of the trail takes the scope as a required parameter
 * (issue #534): a caller cannot ask for "everything", so the only cross-scope reader is the
 * explicit {@code platform_audit_events} view.
 */
public interface OrganizationAuditEventRepository
    extends JpaRepository<OrganizationAuditEvent, UUID> {

  List<OrganizationAuditEvent> findByTenantIdOrderByCreatedAtDesc(UUID tenantId);

  /**
   * First page of the tenant audit trail. The composite index added in V61 keeps this ordered read
   * bounded regardless of how many rows the tenant has accumulated.
   */
  @Query(
      "select e from OrganizationAuditEvent e where e.tenantId = :tenantId"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> firstPage(@Param("tenantId") UUID tenantId, Pageable pageable);

  /**
   * Keyset page strictly older than the supplied cursor. Offset pagination is deliberately avoided
   * so a million-row trail stays constant-time instead of scanning to the requested offset.
   */
  @Query(
      "select e from OrganizationAuditEvent e where e.tenantId = :tenantId"
          + " and (e.createdAt < :before or (e.createdAt = :before and e.id < :beforeId))"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> pageBefore(
      @Param("tenantId") UUID tenantId,
      @Param("before") Instant before,
      @Param("beforeId") UUID beforeId,
      Pageable pageable);

  /** Export window query; the caller bounds the number of returned rows. */
  @Query(
      "select e from OrganizationAuditEvent e where e.tenantId = :tenantId"
          + " and e.createdAt >= :from and e.createdAt < :to"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> exportWindow(
      @Param("tenantId") UUID tenantId,
      @Param("from") Instant from,
      @Param("to") Instant to,
      Pageable pageable);

  /** First page of one scope of the trail, newest first. */
  @Query(
      "select e from OrganizationAuditEvent e where e.scope = :scope"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> firstPageByScope(
      @Param("scope") AuditScope scope, Pageable pageable);

  /** Keyset page strictly older than the cursor, inside one scope. */
  @Query(
      "select e from OrganizationAuditEvent e where e.scope = :scope"
          + " and (e.createdAt < :before or (e.createdAt = :before and e.id < :beforeId))"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> pageBeforeByScope(
      @Param("scope") AuditScope scope,
      @Param("before") Instant before,
      @Param("beforeId") UUID beforeId,
      Pageable pageable);

  /** Export window inside one scope; the caller bounds the number of returned rows. */
  @Query(
      "select e from OrganizationAuditEvent e where e.scope = :scope"
          + " and e.createdAt >= :from and e.createdAt < :to"
          + " order by e.createdAt desc, e.id desc")
  List<OrganizationAuditEvent> exportWindowByScope(
      @Param("scope") AuditScope scope,
      @Param("from") Instant from,
      @Param("to") Instant to,
      Pageable pageable);

  /**
   * Deletes platform rows older than the cutoff through the definer helper: the runtime role holds
   * {@code DELETE} on the table but no DELETE policy, so a direct delete would silently remove
   * nothing. Returns the number of rows actually removed.
   */
  @Query(value = "select awap_purge_platform_audit(:cutoff)", nativeQuery = true)
  int purgePlatformBefore(@Param("cutoff") OffsetDateTime cutoff);
}
