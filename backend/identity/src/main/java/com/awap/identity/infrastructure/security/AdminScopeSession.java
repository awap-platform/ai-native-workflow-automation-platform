package com.awap.identity.infrastructure.security;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Runs one read as the dedicated {@code awap_admin} database role (issue #534).
 *
 * <p>Platform audit rows are visible to that role only (the {@code
 * organization_audit_platform_read} policy in V70). The role is assumed with {@code
 * set_config('role', …, true)}, which is transaction-local exactly like the tenant binding in
 * {@link TenantSessionBinding}: the role disappears at commit or rollback and cannot leak into the
 * next request on the pooled connection.
 *
 * <p>If the grant is missing the failure is loud rather than an empty page, because a silent
 * zero-row result is indistinguishable from "no platform events" and would hide a broken
 * deployment.
 */
@Component
public class AdminScopeSession {

  /** The database role that may read {@code scope = 'PLATFORM'} rows. */
  public static final String ROLE = "awap_admin";

  private static final String ASSUME_ROLE = "SELECT set_config('role', :role, true)";

  private final EntityManager entityManager;

  public AdminScopeSession(EntityManager entityManager) {
    this.entityManager = entityManager;
  }

  /** Assumes the admin role for the current transaction, then runs {@code work} inside it. */
  public <T> T asAdmin(Supplier<T> work) {
    try {
      entityManager.createNativeQuery(ASSUME_ROLE).setParameter("role", ROLE).getSingleResult();
    } catch (PersistenceException | IllegalStateException ex) {
      throw new IllegalStateException(
          "The "
              + ROLE
              + " role is unavailable; the V70 audit migration has not been applied to this database.",
          ex);
    }
    return work.get();
  }
}
