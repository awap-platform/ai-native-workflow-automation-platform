package com.awap.identity.infrastructure.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import jakarta.persistence.Query;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Assuming the admin database role inside one transaction (issue #534). */
class AdminScopeSessionTest {

  private final EntityManager entityManager = mock(EntityManager.class);
  private final Query query = mock(Query.class);
  private final AdminScopeSession session = new AdminScopeSession(entityManager);

  @Test
  void theRoleIsAssumedForTheCurrentTransactionOnly() {
    when(entityManager.createNativeQuery(anyString())).thenReturn(query);
    when(query.setParameter(anyString(), eq(AdminScopeSession.ROLE))).thenReturn(query);
    when(query.getSingleResult()).thenReturn(AdminScopeSession.ROLE);
    AtomicBoolean ran = new AtomicBoolean(false);

    String result =
        session.asAdmin(
            () -> {
              ran.set(true);
              return "rows";
            });

    assertThat(result).isEqualTo("rows");
    assertThat(ran).isTrue();
    verify(entityManager).createNativeQuery("SELECT set_config('role', :role, true)");
    verify(query).setParameter("role", AdminScopeSession.ROLE);
  }

  @Test
  void aMissingGrantFailsLoudlyInsteadOfReturningNothing() {
    when(entityManager.createNativeQuery(anyString()))
        .thenThrow(new PersistenceException("role \"awap_admin\" does not exist"));

    assertThatThrownBy(() -> session.asAdmin(() -> "unreachable"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("awap_admin");
  }

  @Test
  void theWorkIsNeverRunWhenTheRoleCannotBeAssumed() {
    when(entityManager.createNativeQuery(anyString()))
        .thenThrow(new IllegalStateException("closed"));
    AtomicBoolean ran = new AtomicBoolean(false);

    assertThatThrownBy(
            () ->
                session.asAdmin(
                    () -> {
                      ran.set(true);
                      return "rows";
                    }))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("awap_admin");
    assertThat(ran).isFalse();
  }
}
