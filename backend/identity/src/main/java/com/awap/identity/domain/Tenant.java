package com.awap.identity.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.LastModifiedBy;

/** A tenant represents an isolated customer organization with a plan and usage quotas. */
@Entity
@Table(name = "tenants")
public class Tenant {

  @Id
  @Column(nullable = false)
  private UUID id;

  @Column(nullable = false, unique = true)
  private String slug;

  @Column(nullable = false)
  private String name;

  @Column(nullable = false)
  private String plan;

  @Column(name = "max_users", nullable = false)
  private int maxUsers;

  @Column(name = "max_workflows", nullable = false)
  private int maxWorkflows;

  @Column(name = "max_ai_calls_per_month", nullable = false)
  private long maxAiCallsPerMonth;

  @Column(nullable = false)
  private boolean active;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant updatedAt;

  @CreatedBy
  @Column(name = "created_by")
  private UUID createdBy;

  @LastModifiedBy
  @Column(name = "updated_by")
  private UUID updatedBy;

  @Column(nullable = false)
  private boolean deleted;

  @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
  @Column(name = "signup_status", nullable = false)
  private TenantSignupStatus signupStatus = TenantSignupStatus.ACTIVE;

  @Column(name = "verified_at")
  private Instant verifiedAt;

  @jakarta.persistence.Enumerated(jakarta.persistence.EnumType.STRING)
  @Column(name = "deletion_state", nullable = false, length = 20)
  private TenantDeletionState deletionState = TenantDeletionState.ACTIVE;

  protected Tenant() {}

  /** The user that created the tenant; used as the SLA notification owner fallback. */
  public UUID getCreatedBy() {
    return createdBy;
  }

  public Tenant(
      String slug,
      String name,
      String plan,
      int maxUsers,
      int maxWorkflows,
      long maxAiCallsPerMonth) {
    this.id = UUID.randomUUID();
    this.slug = slug;
    this.name = name;
    this.plan = plan;
    this.maxUsers = maxUsers;
    this.maxWorkflows = maxWorkflows;
    this.maxAiCallsPerMonth = maxAiCallsPerMonth;
    this.active = true;
    this.createdAt = Instant.now();
    this.updatedAt = Instant.now();
    this.deleted = false;
    this.signupStatus = TenantSignupStatus.ACTIVE;
  }

  /**
   * Creates a self-service signup (issue #424): the tenant is not usable until the admin address is
   * verified, so every login path can refuse it.
   */
  public static Tenant pendingSignup(String slug, String name, PlanQuotas quotas) {
    Tenant tenant =
        new Tenant(
            slug,
            name,
            PlanQuotas.publicSignupPlan(),
            quotas.maxUsers(),
            quotas.maxWorkflows(),
            quotas.maxAiCallsPerMonth());
    tenant.signupStatus = TenantSignupStatus.PENDING_VERIFICATION;
    // Issue 529: a pending signup is not usable, so the entity must say so everywhere the flag is
    // read (the API contract, tenant listings, quota checks). `awap_activate_tenant` flips both the
    // status and this flag back when the link is opened.
    tenant.active = false;
    tenant.verifiedAt = null;
    return tenant;
  }

  /** True while a tenant deletion is pending: login refuses the tenant from the request on. */
  public boolean isPendingDeletion() {
    return deletionState == TenantDeletionState.PENDING_DELETION;
  }

  public TenantSignupStatus getSignupStatus() {
    return signupStatus;
  }

  public boolean isPendingVerification() {
    return signupStatus == TenantSignupStatus.PENDING_VERIFICATION;
  }

  public void updateLimits(String plan, int maxUsers, int maxWorkflows, long maxAiCallsPerMonth) {
    this.plan = plan;
    this.maxUsers = maxUsers;
    this.maxWorkflows = maxWorkflows;
    this.maxAiCallsPerMonth = maxAiCallsPerMonth;
    this.updatedAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public String getSlug() {
    return slug;
  }

  public String getName() {
    return name;
  }

  public String getPlan() {
    return plan;
  }

  public int getMaxUsers() {
    return maxUsers;
  }

  public int getMaxWorkflows() {
    return maxWorkflows;
  }

  public long getMaxAiCallsPerMonth() {
    return maxAiCallsPerMonth;
  }

  public boolean isActive() {
    return active;
  }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public Instant getUpdatedAt() {
    return updatedAt;
  }

  public boolean isDeleted() {
    return deleted;
  }
}
