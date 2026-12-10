package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Query;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** The signup transaction binds its tenant explicitly; RLS on the delivery table needs it. */
class TenantSessionBindingTest {

  private static final UUID TENANT = UUID.randomUUID();

  @Test
  void bindsTheTenantForTheRestOfTheTransaction() {
    EntityManager entityManager = mock(EntityManager.class);
    Query query = mock(Query.class);
    when(entityManager.createNativeQuery("SELECT set_config('awap.tenant_id', :tenantId, true)"))
        .thenReturn(query);
    when(query.setParameter("tenantId", TENANT.toString())).thenReturn(query);
    when(query.getSingleResult()).thenReturn(TENANT.toString());

    new TenantSessionBinding(entityManager).bind(TENANT);

    verify(query).setParameter("tenantId", TENANT.toString());
    verify(query).getSingleResult();
  }

  @Test
  void aMissingSettingFailsLoudlyInsteadOfWritingToTheWrongTenant() {
    EntityManager entityManager = mock(EntityManager.class);
    Query query = mock(Query.class);
    when(entityManager.createNativeQuery(any(String.class))).thenReturn(query);
    when(query.setParameter(any(String.class), any())).thenReturn(query);
    when(query.getSingleResult()).thenThrow(new PersistenceException("no set_config"));

    assertThatThrownBy(() -> new TenantSessionBinding(entityManager).bind(TENANT))
        .isInstanceOf(PersistenceException.class);
  }
}
