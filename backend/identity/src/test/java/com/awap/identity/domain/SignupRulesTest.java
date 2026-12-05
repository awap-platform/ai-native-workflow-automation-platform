package com.awap.identity.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Plan quotas and disposable domains for public signup (issue #424). */
class SignupRulesTest {

  @Test
  void freeIsThePublicSignupPlan() {
    assertThat(PlanQuotas.publicSignupPlan()).isEqualTo(PlanQuotas.FREE);
    assertThat(PlanQuotas.forPlan("FREE")).isEqualTo(new PlanQuotas(100, 50, 1_000L));
    assertThat(PlanQuotas.forPlan("free").maxUsers()).isEqualTo(100);
  }

  @Test
  void knownPlansGetTheirOwnQuotas() {
    assertThat(PlanQuotas.forPlan("pro")).isEqualTo(new PlanQuotas(500, 250, 10_000L));
    assertThat(PlanQuotas.forPlan(" ENTERPRISE "))
        .isEqualTo(new PlanQuotas(5_000, 2_000, 100_000L));
  }

  @Test
  void unknownOrMissingPlansFallBackToFreeNeverToABiggerTier() {
    assertThat(PlanQuotas.forPlan(null)).isEqualTo(PlanQuotas.forPlan(PlanQuotas.FREE));
    assertThat(PlanQuotas.forPlan("PLATINUM")).isEqualTo(PlanQuotas.forPlan(PlanQuotas.FREE));
    assertThat(PlanQuotas.forPlan("")).isEqualTo(PlanQuotas.forPlan(PlanQuotas.FREE));
  }

  @Test
  void disposableDomainsAreRecognisedIncludingSubdomains() {
    assertThat(DisposableEmailDomains.isDisposable("user@mailinator.com")).isTrue();
    assertThat(DisposableEmailDomains.isDisposable("User@MailInator.com")).isTrue();
    assertThat(DisposableEmailDomains.isDisposable("user@inbox.mailinator.com")).isTrue();
    assertThat(DisposableEmailDomains.isDisposable("user@yopmail.com")).isTrue();
  }

  @Test
  void realDomainsAndMalformedAddressesAreNotFlagged() {
    assertThat(DisposableEmailDomains.isDisposable("user@acme.com")).isFalse();
    assertThat(DisposableEmailDomains.isDisposable("mailinator.com")).isFalse();
    assertThat(DisposableEmailDomains.isDisposable("user@")).isFalse();
    assertThat(DisposableEmailDomains.isDisposable(null)).isFalse();
    assertThat(DisposableEmailDomains.domainOf("user@acme.com")).isEqualTo("acme.com");
    assertThat(DisposableEmailDomains.domainOf(null)).isEmpty();
    assertThat(DisposableEmailDomains.blockedDomains()).isNotEmpty();
  }
}
