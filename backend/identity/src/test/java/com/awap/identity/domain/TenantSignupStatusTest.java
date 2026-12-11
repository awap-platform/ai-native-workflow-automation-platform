package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** The pending signup state a self-service tenant starts in (issue 424, contract fixed in 529). */
class TenantSignupStatusTest {

  private static PlanQuotas quotas() {
    return PlanQuotas.forPlan("FREE");
  }

  @Test
  void aPendingSignupIsNeitherActiveNorVerified() {
    Tenant tenant = Tenant.pendingSignup("acme-corp", "Acme Corp", quotas());

    assertThat(tenant.getSignupStatus()).isEqualTo(TenantSignupStatus.PENDING_VERIFICATION);
    // Issue 529: `active` is what the API contract and the tenant listings read. A pending workspace
    // must not claim to be active before the admin has opened the verification link.
    assertThat(tenant.isActive()).isFalse();
    assertThat(tenant.isPendingVerification()).isTrue();
  }

  @Test
  void aDirectlyCreatedTenantStaysActive() {
    Tenant tenant =
        new Tenant("seed", "Seed Tenant", PlanQuotas.publicSignupPlan(), 100, 50, 1000);

    assertThat(tenant.getSignupStatus()).isEqualTo(TenantSignupStatus.ACTIVE);
    assertThat(tenant.isActive()).isTrue();
    assertThat(tenant.isPendingVerification()).isFalse();
  }
}
