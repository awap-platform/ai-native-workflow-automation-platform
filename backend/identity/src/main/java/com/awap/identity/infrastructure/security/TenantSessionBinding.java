package com.awap.identity.infrastructure.security;

import jakarta.persistence.EntityManager;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Binds an explicit tenant to the current transaction (issue 522).
 *
 * <p>Public signup writes its rows before any authenticated caller exists, so {@link TenantContext}
 * is empty and {@code TenantContextTransactionAspect} has nothing to propagate. RLS-protected
 * tables reject such a write ({@code notification_deliveries} requires an exact tenant match), so
 * the signup transaction binds the tenant it just created for the rest of that transaction.
 *
 * <p>{@code set_config(..., true)} is transaction-local: the binding disappears with the commit or
 * the rollback and cannot leak into the next request on the pooled connection.
 */
@Component
public class TenantSessionBinding {

  private final EntityManager entityManager;

  public TenantSessionBinding(EntityManager entityManager) {
    this.entityManager = entityManager;
  }

  /** Makes {@code tenantId} the RLS tenant of the transaction that is currently open. */
  public void bind(UUID tenantId) {
    entityManager
        .createNativeQuery("SELECT set_config('awap.tenant_id', :tenantId, true)")
        .setParameter("tenantId", tenantId.toString())
        .getSingleResult();
  }
}
