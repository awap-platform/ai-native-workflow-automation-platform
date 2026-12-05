package com.awap.identity.domain;

import java.util.Locale;

/**
 * Default quota per plan, applied when a tenant is created (issue #424).
 *
 * <p>Signup used to hard-code {@code FREE, 100, 50, 1000}; the numbers live here so the plan and
 * the limits cannot drift apart and an unknown plan cannot silently grant the largest quota.
 */
public record PlanQuotas(int maxUsers, int maxWorkflows, long maxAiCallsPerMonth) {

  public static final String FREE = "FREE";
  public static final String PRO = "PRO";
  public static final String ENTERPRISE = "ENTERPRISE";

  // FREE keeps the values public signup used before the hardening (issue #424); lowering them would
  // break every existing workspace that onboarded through the old hard-coded row.
  private static final PlanQuotas FREE_QUOTAS = new PlanQuotas(100, 50, 1_000L);
  private static final PlanQuotas PRO_QUOTAS = new PlanQuotas(500, 250, 10_000L);
  private static final PlanQuotas ENTERPRISE_QUOTAS = new PlanQuotas(5_000, 2_000, 100_000L);

  /**
   * Quotas for {@code plan}; unknown or missing plans fall back to FREE, never to a bigger tier.
   */
  public static PlanQuotas forPlan(String plan) {
    String normalised = plan == null ? FREE : plan.trim().toUpperCase(Locale.ROOT);
    return switch (normalised) {
      case PRO -> PRO_QUOTAS;
      case ENTERPRISE -> ENTERPRISE_QUOTAS;
      default -> FREE_QUOTAS;
    };
  }

  /** The plan a public signup is allowed to pick; public signup never starts above FREE. */
  public static String publicSignupPlan() {
    return FREE;
  }
}
